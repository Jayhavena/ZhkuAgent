package com.zhku.knowledge.testing;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IfTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ModifiersTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeTestLayerContractTest {
    private static final Path REPOSITORY = locateRepositoryRoot();
    private static final Path SOURCES = REPOSITORY.resolve("knowledge/src/test/java");
    private static final String CANONICAL_LAYERS = TestLayers.class.getName();
    private static final Set<String> ONLINE_PROPERTIES = Set.of(
            "zhku.rag.smoke", "zhku.campus.live", "zhku.applicability.online");
    private static final Map<Path, CompilationUnitTree> UNITS = new LinkedHashMap<>();

    private static Path locateRepositoryRoot() {
        String configured = System.getProperty("zhku.repo.root");
        if (configured != null && !configured.isBlank()) {
            Path candidate = Path.of(configured).toAbsolutePath().normalize();
            if (isRepositoryRoot(candidate)) {
                return candidate;
            }
        }
        try {
            var source = KnowledgeTestLayerContractTest.class.getProtectionDomain().getCodeSource();
            if (source != null && source.getLocation() != null) {
                Path found = walkUpToRepositoryRoot(Path.of(source.getLocation().toURI()));
                if (found != null) {
                    return found;
                }
            }
        } catch (Exception ignored) {
            // 回退到工作目录祖先扫描，保证不同 IDE 或测试运行器均可定位仓库根。
        }
        Path fromCwd = walkUpToRepositoryRoot(Path.of("").toAbsolutePath().normalize());
        if (fromCwd != null) {
            return fromCwd;
        }
        throw new IllegalStateException("无法定位仓库根目录（缺少 knowledge/pom.xml 与测试源码目录）");
    }

    private static Path walkUpToRepositoryRoot(Path start) {
        for (Path cursor = start.toAbsolutePath().normalize(); cursor != null; cursor = cursor.getParent()) {
            if (isRepositoryRoot(cursor)) {
                return cursor;
            }
        }
        return null;
    }

    private static boolean isRepositoryRoot(Path candidate) {
        return Files.isRegularFile(candidate.resolve("knowledge/pom.xml"))
                && Files.isDirectory(candidate.resolve("knowledge/src/test/java"));
    }

    @BeforeAll
    static void parseTests() throws Exception {
        // 只解析语法，不加载测试类。静态初始化可能连库，注释和字符串中的注解也不应算作标签。
        List<Path> files;
        try (var paths = Files.walk(SOURCES)) {
            files = paths.filter(path -> path.toString().endsWith(".java")).sorted().toList();
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, manager, diagnostics, List.of("-proc:none"),
                    null, manager.getJavaFileObjectsFromPaths(files));
            for (var unit : task.parse()) {
                UNITS.put(REPOSITORY.relativize(Path.of(unit.getSourceFile().toUri())), unit);
            }
        }
        assertThat(diagnostics.getDiagnostics())
                .noneMatch(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR);
        assertThat(UNITS).hasSize(files.size());
    }

    @Test
    void ciCoreClassesAndRequiredMethodsStayInOfflineGate() throws Exception {
        var json = new ObjectMapper();
        var selector = json.readTree(REPOSITORY.resolve("knowledge/scripts/core-regression.json").toFile());
        // 选择器是类名数组，矩阵则锁定其中有明确验收责任的方法。
        var coreClasses = new ArrayList<String>();
        selector.path("testClasses").forEach(entry -> coreClasses.add(entry.asText()));
        assertThat(coreClasses).hasSize(25).doesNotHaveDuplicates();
        for (String name : coreClasses) {
            var matches = UNITS.entrySet().stream()
                    .filter(entry -> entry.getKey().getFileName().toString().equals(name + ".java"))
                    .map(Map.Entry::getValue).toList();
            assertThat(matches).as("核心测试源码 %s", name).hasSize(1);
            var unit = matches.getFirst();
            var topClass = topLevelClass(unit, name);
            // 连同内部 @Nested 类与全部方法一并检查，防止局部加标签把核心用例移出默认离线门禁。
            new TreeScanner<Void, Void>() {
                @Override
                public Void visitClass(ClassTree type, Void unused) {
                    assertThat(tags(unit, type.getModifiers()))
                            .as("核心测试类 %s#%s", name, type.getSimpleName()).isEmpty();
                    return super.visitClass(type, unused);
                }

                @Override
                public Void visitMethod(MethodTree method, Void unused) {
                    assertThat(tags(unit, method.getModifiers()))
                            .as("核心测试方法 %s#%s", name, method.getName()).isEmpty();
                    return super.visitMethod(method, unused);
                }
            }.scan(topClass, null);
        }
        var matrix = json.readTree(REPOSITORY.resolve("docs/agent/m3/acceptance-20261117/matrix.json").toFile());
        assertThat(matrix.path("cases").size()).isPositive();
        for (var acceptance : matrix.path("cases")) {
            String className = acceptance.path("testClass").asText();
            String methodName = acceptance.path("testMethod").asText();
            assertThat(coreClasses).contains(className);
            Path path = Path.of(acceptance.path("testPath").asText());
            var unit = UNITS.get(path);
            assertThat(unit).as("矩阵测试源码 %s", path).isNotNull();
            var methods = topLevelClass(unit, className).getMembers().stream()
                    .filter(MethodTree.class::isInstance).map(MethodTree.class::cast)
                    .filter(method -> method.getName().contentEquals(methodName)).toList();
            assertThat(methods).as("矩阵要求的方法 %s#%s", className, methodName).hasSize(1);
            assertThat(tags(unit, methods.getFirst().getModifiers()))
                    .as("矩阵要求的方法 %s#%s", className, methodName).isEmpty();
        }
    }

    @Test
    void tagValuesAreCanonical() {
        UNITS.forEach((path, unit) -> new TreeScanner<Void, Void>() {
            @Override
            public Void visitAnnotation(AnnotationTree annotation, Void unused) {
                if (annotationName(annotation).equals("Tag")) {
                    assertThat(TestLayers.ALL_TAGS).as("未知测试层 %s: %s", path, annotation)
                            .contains(tagValue(unit, annotation));
                }
                return super.visitAnnotation(annotation, unused);
            }
        }.scan(unit, null));
    }

    @Test
    void tempDbClassesDeclareTempDbAtClassLevel() {
        UNITS.forEach((path, unit) -> {
            String fileName = path.getFileName().toString();
            if (fileName.matches(".*TempDb.*Test\\.java")) {
                String name = fileName.substring(0, fileName.length() - ".java".length());
                assertThat(tags(unit, topLevelClass(unit, name).getModifiers()))
                        .as("临时库测试类 %s", path).contains(TestLayers.TEMPDB);
            }
        });
    }

    @Test
    void postgresMigrationCallsRequireClassTag() {
        UNITS.forEach((path, unit) -> assertThat(missingTempDbTags(unit))
                .as("临时库测试缺少类级 tempdb 标签 %s", path).isEmpty());
    }

    // 真实迁移入口不依赖测试命名。只认项目的显式调用，不能按 JDBC URL、注释或 DataSource 推断。
    private static boolean migratesPostgres(CompilationUnitTree unit, ClassTree type) {
        String helper = "com.zhku.knowledge.ZhkuFlywayTestSupport";
        boolean samePackage = "com.zhku.knowledge".equals(String.valueOf(unit.getPackageName()));
        var receivers = new java.util.HashSet<>(Set.of(helper + "."));
        var staticMethods = new java.util.HashSet<String>();
        if (samePackage) receivers.add("ZhkuFlywayTestSupport.");
        for (var entry : unit.getImports()) {
            String name = entry.getQualifiedIdentifier().toString();
            if (name.equals(helper) || name.equals("com.zhku.knowledge.*")) receivers.add("ZhkuFlywayTestSupport.");
            if (entry.isStatic() && name.startsWith(helper + ".")) staticMethods.add(name.substring(helper.length() + 1));
        }
        var found = new AtomicBoolean();
        new TreeScanner<Void, Set<String>>() {
            private boolean helperCall(MethodInvocationTree call, String method) {
                String target = call.getMethodSelect().toString();
                return receivers.stream().anyMatch(prefix -> target.equals(prefix + method))
                        || target.equals(method) && (staticMethods.contains(method) || staticMethods.contains("*"));
            }

            private ExpressionTree unwrap(ExpressionTree expression) {
                while (expression instanceof ParenthesizedTree parens) expression = parens.getExpression();
                return expression;
            }

            private boolean factory(ExpressionTree expression) {
                return unwrap(expression) instanceof MethodInvocationTree call
                        && (helperCall(call, "flyway") || helperCall(call, "flywayIn"));
            }

            @Override public Void visitClass(ClassTree nested, Set<String> ignored) {
                return super.visitClass(nested, new java.util.HashSet<>());
            }

            @Override public Void visitBlock(BlockTree block, Set<String> outer) {
                // 只跟踪本地声明的明确来源。退出作用域不带出新变量，重赋值后不再推断来源。
                var locals = new java.util.HashSet<>(outer);
                for (var statement : block.getStatements()) {
                    scan(statement, locals);
                    if (statement instanceof VariableTree variable && factory(variable.getInitializer())) {
                        locals.add(variable.getName().toString());
                    }
                }
                outer.retainAll(locals);
                return null;
            }

            @Override public Void visitAssignment(AssignmentTree assignment, Set<String> locals) {
                super.visitAssignment(assignment, locals);
                if (assignment.getVariable() instanceof IdentifierTree id) locals.remove(id.getName().toString());
                return null;
            }

            @Override public Void visitMethodInvocation(MethodInvocationTree call, Set<String> locals) {
                if (helperCall(call, "migrate")) found.set(true);
                if (call.getMethodSelect() instanceof MemberSelectTree method
                        && method.getIdentifier().contentEquals("migrate") && call.getArguments().isEmpty()) {
                    var receiver = unwrap(method.getExpression());
                    if (factory(receiver) || receiver instanceof IdentifierTree id && locals.contains(id.getName().toString())) {
                        found.set(true);
                    }
                }
                return super.visitMethodInvocation(call, locals);
            }
        }.scan(type, Set.of());
        return found.get();
    }

    @Test
    void directMigrationNeedsClassTagEvenWithoutTempDbInName() throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var manager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            var file = new javax.tools.SimpleJavaFileObject(java.net.URI.create("string:///Fixture.java"),
                    JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return """
                            import com.zhku.knowledge.ZhkuFlywayTestSupport;
                            import static com.zhku.knowledge.ZhkuFlywayTestSupport.migrate;
                            import static com.zhku.knowledge.ZhkuFlywayTestSupport.flyway;
                            class ChainTest { void run() { flyway(url,user,password,location).migrate(); } }
                            class VariableTest { void run() {
                                var db = ZhkuFlywayTestSupport.flywayIn(url,user,password,location,schema);
                                if (ready) db.migrate();
                            } }
                            class ConfigOnlyTest {
                                void reject() { assertThrows(Exception.class, () -> flyway(bad,user,password,location)); }
                                void inspect() { var db = flyway(url,user,password,location); db.info(); }
                                void differentScope() { var db = mock(Flyway.class); db.migrate(); }
                                void reassigned() {
                                    var f = flyway(url,user,password,location);
                                    f = mock(Flyway.class);
                                    f.migrate();
                                }
                            }
                            class NewTest { @Test void run() { migrate(url,user,password); } }
                            @Tag("tempdb") class TaggedTest { @Test void run() { migrate(url,user,password); } }
                            class LocalTest {
                                // ZhkuFlywayTestSupport.migrate(url,user,password)
                                @Test void run() { DriverManager.getConnection("jdbc:h2:mem:demo"); mock.migrate(); }
                            }
                            """;
                }
            };
            var task = (JavacTask) compiler.getTask(null, manager, null, List.of("-proc:none"), null, List.of(file));
            var unit = task.parse().iterator().next();
            assertThat(missingTempDbTags(unit)).containsExactly("ChainTest", "VariableTest", "NewTest");
        }
    }

    private static List<String> missingTempDbTags(CompilationUnitTree unit) {
        return unit.getTypeDecls().stream().filter(ClassTree.class::isInstance).map(ClassTree.class::cast)
                .filter(type -> type.getSimpleName().toString().matches("Test.*|.*(?:Test|Tests|TestCase)"))
                .filter(type -> !tags(unit, type.getModifiers()).contains(TestLayers.TEMPDB))
                .filter(type -> migratesPostgres(unit, type))
                .map(type -> type.getSimpleName().toString()).toList();
    }

    @Test
    void providerConditionsRequireAnOnlineTag() {
        UNITS.forEach((path, unit) -> new TreeScanner<Void, Boolean>() {
            @Override
            public Void visitClass(ClassTree type, Boolean parentOnline) {
                boolean online = requireOnline(type.getModifiers(), parentOnline, type.getSimpleName().toString());
                return super.visitClass(type, online);
            }

            @Override
            public Void visitMethod(MethodTree method, Boolean parentOnline) {
                boolean online = requireOnline(method.getModifiers(), parentOnline, method.getName().toString());
                return super.visitMethod(method, online);
            }

            private boolean requireOnline(ModifiersTree modifiers, boolean parentOnline, String declaration) {
                boolean online = parentOnline || tags(unit, modifiers).contains(TestLayers.ONLINE);
                if (hasProviderCondition(modifiers)) {
                    assertThat(online).as("供应商条件缺少 online 标签 %s#%s", path, declaration).isTrue();
                }
                return online;
            }
        }.scan(unit, false));
    }

    @Test
    void javaExecutableNamesAreOsAware() {
        UNITS.forEach((path, unit) -> {
            if (path.getFileName().toString().equals("JavaExecutables.java")) {
                return;
            }
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitLiteral(LiteralTree literal, Void unused) {
                    if ("java".concat(".exe").equals(literal.getValue())) {
                        assertThat(isGuardedByOsCheckAtUseSite(unit, getCurrentPath()))
                                .as("出现 Windows Java 可执行文件名但调用点未做系统分支判断，请改用 JavaExecutables：%s", path)
                                .isTrue();
                    }
                    return super.visitLiteral(literal, unused);
                }
            }.scan(unit, null);
        });
    }

    private static boolean isGuardedByOsCheckAtUseSite(CompilationUnitTree unit, TreePath literalPath) {
        for (TreePath cursor = literalPath; cursor != null && cursor.getParentPath() != null; cursor = cursor.getParentPath()) {
            Tree child = cursor.getLeaf();
            Tree parent = cursor.getParentPath().getLeaf();
            if (parent instanceof ConditionalExpressionTree cond
                    && (child == cond.getTrueExpression() || child == cond.getFalseExpression())
                    && containsOsNameCheck(unit, cond.getCondition())) {
                return true;
            }
            if (parent instanceof IfTree branch
                    && (child == branch.getThenStatement() || child == branch.getElseStatement())
                    && containsOsNameCheck(unit, branch.getCondition())) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsOsNameCheck(CompilationUnitTree unit, ExpressionTree condition) {
        boolean staticGetProperty = unit.getImports().stream().anyMatch(imported ->
                imported.isStatic() && Set.of("java.lang.System.getProperty", "java.lang.System.*")
                        .contains(imported.getQualifiedIdentifier().toString()));
        var found = new AtomicBoolean(false);
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitMethodInvocation(MethodInvocationTree invocation, Void unused) {
                String select = invocation.getMethodSelect().toString();
                boolean getPropertyCall = select.matches("(?:java\\.lang\\.)?System\\.getProperty")
                        || (staticGetProperty && select.equals("getProperty"));
                if (getPropertyCall
                        && !invocation.getArguments().isEmpty()
                        && "os.name".equals(stringLiteral(invocation.getArguments().getFirst()))) {
                    found.set(true);
                }
                return super.visitMethodInvocation(invocation, unused);
            }
        }.scan(condition, null);
        return found.get();
    }

    private static ClassTree topLevelClass(CompilationUnitTree unit, String name) {
        return unit.getTypeDecls().stream().filter(ClassTree.class::isInstance).map(ClassTree.class::cast)
                .filter(type -> type.getSimpleName().contentEquals(name)).findFirst().orElseThrow();
    }

    private static List<String> tags(CompilationUnitTree unit, ModifiersTree modifiers) {
        var found = new ArrayList<String>();
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitAnnotation(AnnotationTree annotation, Void unused) {
                if (annotationName(annotation).equals("Tag")) {
                    found.add(tagValue(unit, annotation));
                }
                return super.visitAnnotation(annotation, unused);
            }
        }.scan(modifiers.getAnnotations(), null);
        return found;
    }

    private static boolean hasProviderCondition(ModifiersTree modifiers) {
        var found = new AtomicBoolean(false);
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitAnnotation(AnnotationTree annotation, Void unused) {
                if (providerCondition(annotation)) {
                    found.set(true);
                }
                return super.visitAnnotation(annotation, unused);
            }
        }.scan(modifiers.getAnnotations(), null);
        return found.get();
    }

    private static String annotationName(AnnotationTree annotation) {
        String type = annotation.getAnnotationType().toString();
        return type.substring(type.lastIndexOf('.') + 1);
    }

    private static String tagValue(CompilationUnitTree unit, AnnotationTree annotation) {
        var argument = annotation.getArguments().getFirst();
        if (argument instanceof AssignmentTree assignment) {
            argument = assignment.getExpression();
        }
        var literal = stringLiteral(argument);
        if (literal != null) {
            return literal;
        }
        String reference = argument.toString();
        String field = reference.substring(reference.lastIndexOf('.') + 1);
        boolean canonical = reference.equals("TestLayers." + field)
                || reference.equals(CANONICAL_LAYERS + "." + field)
                || reference.equals(field) && unit.getImports().stream().anyMatch(imported ->
                        imported.isStatic() && Set.of(CANONICAL_LAYERS + "." + field, CANONICAL_LAYERS + ".*")
                                .contains(imported.getQualifiedIdentifier().toString()));
        if (canonical) {
            try {
                return (String) TestLayers.class.getField(field).get(null);
            } catch (ReflectiveOperationException | ClassCastException cause) {
                throw new AssertionError("无效测试层常量 " + reference, cause);
            }
        }
        throw new AssertionError("测试层须使用已知标签或 TestLayers 常量：" + reference);
    }

    private static boolean providerCondition(AnnotationTree annotation) {
        String type = annotationName(annotation);
        return annotation.getArguments().stream().filter(AssignmentTree.class::isInstance)
                .map(AssignmentTree.class::cast).filter(arg -> arg.getVariable().toString().equals("named"))
                .map(arg -> stringLiteral(arg.getExpression())).filter(Objects::nonNull)
                .anyMatch(name -> type.equals("EnabledIfEnvironmentVariable") && name.equals("DASHSCOPE_API_KEY")
                        || type.equals("EnabledIfSystemProperty") && ONLINE_PROPERTIES.contains(name));
    }

    private static String stringLiteral(ExpressionTree expression) {
        return expression instanceof LiteralTree literal && literal.getValue() instanceof String value ? value : null;
    }
}
