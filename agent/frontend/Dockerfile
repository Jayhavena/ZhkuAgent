# 前端构建阶段
FROM node:20-alpine AS build
WORKDIR /app
ARG VITE_ENTRY_MODE=student
ENV VITE_ENTRY_MODE=${VITE_ENTRY_MODE}
# 先复制清单与锁文件以复用依赖缓存，降低 2C2G 云服务器重复构建耗时。
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY . .
RUN npm run build

# 运行阶段 - 使用 nginx 托管静态文件
FROM nginx:alpine
# 复制构建产物到 nginx 静态文件目录
COPY --from=build /app/dist /usr/share/nginx/html
# 默认保留 host.docker.internal 兼容旧宿主机预览；仅替换后端主机与端口，保留 Nginx 自身的 $uri 等变量。
ENV ZHKU_CONTROLLED_BACKEND_HOST=host.docker.internal
ENV NGINX_ENVSUBST_FILTER=^ZHKU_CONTROLLED_BACKEND_(HOST|PORT)$
COPY nginx.conf /etc/nginx/templates/default.conf.template
# 暴露端口
EXPOSE 80
# 启动 Nginx
CMD ["nginx", "-g", "daemon off;"]
