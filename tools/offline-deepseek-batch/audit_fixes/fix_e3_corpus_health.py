#!/usr/bin/env python3
"""把切片内上下文缺口与内部目标在语料中不可达分开计账。"""

from collections import Counter, defaultdict
import re
import sys

from common import EXT, INPUT, ROOT, atomic_write, index, jsonl, read_chunks, read_rows

sys.path.insert(0, str(ROOT / "tools/offline-deepseek-batch"))
from stage2_common import article_number, chinese_number

SAME = "SAME_CLAUSE_PARENT_CHILD"
OTHER = "SAME_REGULATION_OTHER_CLAUSE"
EXTERNAL = "EXTERNAL_MATERIAL"
UNRESOLVED = "UNRESOLVED_DANGLING"
NUM = r"[零〇一二两三四五六七八九十百千0-9]+"
ARTICLE = re.compile(rf"第\s*({NUM}(?:\s*[、，,]\s*{NUM})*)\s*条")
LOCAL = re.compile(r"前款|前项|上述|前述|以上|下列|以下|本条|本款|此项|该项|该款|该条|如下|所列|第.+款")
WHOLE = re.compile(r"本(?:(?:管理|评选|实施)?办法|规[定程]|细则|条例|章程|制度|方案|规则|章|节)(?:的|第|相关|相近|有关|中|所|规定|执行|为准|处理|[》）。，；]|$)")
MATERIAL = re.compile(
    r"附件|附录|附表|另行|另[有作]|外部|未尽事宜|《[^》]+》|有关部门|提供的|教务部认定|"
    r"相关(?:规则|要求|政策)|学校规定|校规|国家|上级|认定结果|鉴定结果|考试规则|具体办法|"
    r"规定|议事规则|标准|细则|通知|文件|方案|政策|表格|图示|微信|详见|指引|章程|名单|数据|"
    r"发表|刊物|材料|按.*认定|\S+认定为准"
)


def root_id(chunk):
    return chunk.get("parentChunkId") or chunk["chunkId"]


def regulation(chunk):
    first = chunk["hierarchyPath"].split(" > ")[0]
    # 导出首段是学校章程，原层级仅有章节标题。统一作用域才能解析其跨章引用。
    if re.match(r"^第.+章(?:\s|$)", first) and int(chunk["chunkId"].split("-")[1]) <= 96:
        return "仲恺农业工程学院章程"
    return first


class Resolver:
    def __init__(self, chunks):
        self.chunks = chunks
        self.regulations = defaultdict(list)
        self.articles = defaultdict(list)
        for cid in sorted(chunks):
            chunk = chunks[cid]
            if cid == root_id(chunk):
                scope = regulation(chunk)
                self.regulations[scope].append(chunk)
                numbers = {article_number(chunk["clauseId"])}
                # OCR 把第六条写成“笫六条”并并入第五条；正文行首条号也必须建索引。
                numbers.update(chinese_number(n) for n in re.findall(
                    rf"(?m)^\s*[第笫]\s*({NUM})\s*条", chunk["text"]))
                for number in numbers - {None}:
                    self.articles[scope, number].append(chunk)

    def resolve(self, chunk, ref, located):
        cid = chunk["chunkId"]
        parent = self.chunks[root_id(chunk)]
        phrase, hint = ref["phrase"], ref["targetHint"]
        scope = regulation(parent)
        text = phrase + "。" + hint
        offset = parent["text"].find(phrase)
        before, after = parent["text"][:max(0, offset)].strip(), parent["text"][offset + len(phrase):].strip()
        if not located:
            return UNRESOLVED, [], "PHRASE_NOT_VERBATIM", False

        # 标题明确指向别的材料时，定位其在手册中的副本也仍保留外部材料属性。
        titles = {t for t in re.findall(r"《([^》]+)》", text) if t not in {scope, "办法", "规定", "细则", "条例"}}
        external = sorted({r["chunkId"] for title in titles for r in self.regulations.get(title, [])})
        mentions = {chinese_number(n.strip()) for group in ARTICLE.findall(text)
                    for n in re.split(r"[、，,]", group)}
        if mentions and not titles:
            targets = [self.articles[scope, n] for n in sorted(mentions - {None})]
            if not targets or any(len(rows) != 1 for rows in targets):
                return UNRESOLVED, [], "INTERNAL_ARTICLE_MISSING_OR_AMBIGUOUS", True
            ids = [rows[0]["chunkId"] for rows in targets]
            return (SAME if ids == [root_id(chunk)] else OTHER), ids, "ARTICLE_INDEX", False

        if re.search(r"^(?:本条|前款|前项|上述|前述|以上|下列|以下|此项|该款|该项)", phrase) or (
            LOCAL.search(text) and not titles and not MATERIAL.search(phrase)
        ):
            if not ref["missingInCurrentChunk"]:
                return SAME, [cid], "LOCAL_CONTEXT", False
            forward = bool(re.search(r"以下|下列|如下", phrase))
            directional_context = re.search(r"[\u4e00-\u9fff]{2}", after if forward else before)
            if ((cid != root_id(chunk) and offset >= 0 and directional_context)
                    or (forward and offset >= 0 and directional_context)
                    or ("本条" in text and offset >= 0 and parent["text"] != phrase)):
                return SAME, [root_id(chunk)], "PARENT_CONTEXT", False
            if phrase.startswith("以上学分绩点") and "学分绩点之和" in before:
                return SAME, [root_id(chunk)], "PRECEDING_FORMULA", False
            if "上述所列情节" in phrase and "考试" in after:
                earlier = [r["chunkId"] for r in self.regulations[scope]
                           if r["chunkId"] < cid and r["sectionTitle"] == chunk["sectionTitle"]
                           and re.search(r"考试.{0,5}(?:违纪|作弊)", r["text"])]
                if earlier:
                    return OTHER, earlier, "EARLIER_EXAM_DISCIPLINE_CLAUSES", False
            if "以上已有条款" in phrase:
                ids = [r["chunkId"] for r in self.regulations[scope] if r["chunkId"] < cid]
                if ids:
                    return OTHER, ids, "EARLIER_REGULATION_CLAUSES", False

        if "试题要求同前" in phrase:
            prior = [r for r in self.regulations[scope] if r["chunkId"] < cid
                     and r["chapterTitle"] == chunk["chapterTitle"] and "题型结构" in r["text"]]
            if prior:
                return OTHER, [prior[-1]["chunkId"]], "EARLIER_EXAM_REQUIREMENTS", False
            return UNRESOLVED, [], "INTERNAL_CONTEXT_NOT_FOUND", True

        if (WHOLE.search(text) or phrase == "相近条款") and not titles and not re.search(r"另行|另有|附件|附表", phrase):
            whole = self.regulations[scope]
            if re.search(r"本章(?:的|所|规定|$|。)", text):
                whole = [r for r in whole if r["chapterTitle"] == chunk["chapterTitle"]]
            if re.search(r"本节(?:的|所|规定|$|。)", text):
                whole = [r for r in whole if r["sectionTitle"] == chunk["sectionTitle"]]
            ids = [r["chunkId"] for r in whole if r["chunkId"] != root_id(chunk)]
            if ids:
                return OTHER, ids, "REGULATION_SCOPE_REFERENCE", False
            return SAME, [root_id(chunk)], "SINGLE_CLAUSE_REGULATION_SCOPE", False

        if not ref["missingInCurrentChunk"]:
            return SAME, [cid], "LOCAL_CONTEXT", False
        if titles or MATERIAL.search(text):
            return EXTERNAL, external, "EXTERNAL_DOCUMENT_OR_DATA", False

        # 只有原文中可定位且声称存在的内部目标才记真断链。泛称不提供可核验目标。
        if LOCAL.search(text) and cid != root_id(chunk) and offset >= 0:
            return SAME, [root_id(chunk)], "PARENT_CONTEXT", False
        if LOCAL.search(text):
            return UNRESOLVED, [], "INTERNAL_CONTEXT_NOT_FOUND", True
        return EXTERNAL, [], "NO_SPECIFIC_INTERNAL_TARGET", False


def main():
    chunks = read_chunks()
    resolver = Resolver(chunks)
    source = index((row for path in sorted((INPUT / "ext").glob("e3a_shard_??.jsonl"))
                    for row in read_rows(path)), "task_id")
    records = index((row for path in sorted(EXT.glob("e3a_shard_??.jsonl"))
                     for row in read_rows(path)), "task_id")
    if set(source) != set(records) or {r["meta"]["chunkId"] for r in source.values()} != set(chunks):
        raise ValueError("E3A 输入、输出或语料覆盖不完整")
    boolean_issues, phrase_issues, resolved = [], [], []
    for task, original in sorted(source.items()):
        value = records[task]["parsed_json"]
        cid = value["chunkId"]
        if cid != original["meta"]["chunkId"]:
            raise ValueError(f"E3A 锚点不一致：{task}")
        chunk = chunks[cid]
        missing = any(r["missingInCurrentChunk"] for r in value["references"])
        if missing != value["hasDanglingRef"]:
            boolean_issues.append((cid, value["hasDanglingRef"], missing))
        for ref in value["references"]:
            located = ref["phrase"] in chunk["text"]
            if not located:
                phrase_issues.append((cid, ref["phrase"]))
            category, ids, reason, dangling = resolver.resolve(chunk, ref, located)
            resolved.append({**ref, "chunkId": cid, "phraseLocated": located,
                             "originalHasDanglingRef": value["hasDanglingRef"],
                             "correctedHasMissingContext": missing, "resolution": category,
                             "targetChunkIds": ids, "resolutionBasis": reason,
                             "countsAsCorpusDangling": dangling})
    stats = Counter(r["resolution"] for r in resolved)
    missing = [r for r in resolved if r["missingInCurrentChunk"]]
    dangling = [r for r in resolved if r["countsAsCorpusDangling"]]
    lines = ["# E3 语料健康 v2", "",
             f"覆盖 {len(chunks)} 个切片、{len(resolved)} 条原始指代标注。"
             f"原标注的切片内缺上下文 {len(missing)} 条（{len({r['chunkId'] for r in missing})} 个切片），"
             f"其中逐字定位 {sum(r['phraseLocated'] for r in missing)} 条。"
             f"全语料内部真断链 {len(dangling)} 条（{len({r['chunkId'] for r in dangling})} 个切片）。", "",
             "| 分类 | 条数 |", "| --- | ---: |",
             *(f"| {c} | {stats[c]} |" for c in (SAME, OTHER, EXTERNAL, UNRESOLVED)), "",
             "按父子正文、同规章条号索引、同规章前后文与明确外部材料区分。"
             "规章级泛指只定位范围。外部材料和未逐字定位的短语均不计入真断链。", "",
             f"## 布尔不一致（{len(boolean_issues)}）", "",
             *(f"- {cid}：{original} → {corrected}" for cid, original, corrected in boolean_issues), "",
             f"## 未逐字定位（{len(phrase_issues)}）", "",
             *(f"- {cid}：{phrase}" for cid, phrase in phrase_issues), "",
             "## 真断链明细", "",
             *(f"- {r['chunkId']}：{r['phrase']}（{r['resolutionBasis']}）" for r in dangling)]
    atomic_write(EXT / "e3_resolved_refs_v2.jsonl", jsonl(resolved))
    atomic_write(EXT / "e3_corpus_health_v2.md", "\n".join(lines) + "\n")
    print("\n".join(lines))


if __name__ == "__main__":
    main()
