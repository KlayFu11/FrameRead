# 构建上下文为仓库根目录（client/src 引用了 extension/lib 下的共享模块）。
# 单独构建示例：docker build -f client/Dockerfile -t frameread-client .
FROM node:22-alpine AS builder
WORKDIR /workspace/client

COPY client/package.json client/package-lock.json ./
RUN npm ci

COPY extension/lib /workspace/extension/lib
COPY extension/package.json /workspace/extension/package.json
COPY client/ ./
RUN npm run build

FROM nginx:1.27-alpine
COPY client/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=builder /workspace/client/dist /usr/share/nginx/html

EXPOSE 80

HEALTHCHECK --interval=10s --timeout=3s --start-period=10s --retries=6 \
    CMD wget -q -O /dev/null http://127.0.0.1:80/ || exit 1
