#!/bin/sh
# config/env.sh —— 后端运行环境变量
#
# 复制本文件为 config/env.sh（发行包已内置），按实际环境修改后由 bin/service.sh 自动加载。
# 只改这个文件即可，不要改 jar 内的 application.properties。

# 数据库（PostgreSQL）
export DB_HOST="localhost"
export DB_PORT="5432"
export DB_NAME="addax_admin"
export DB_USERNAME="addax_admin"
export DB_PASSWORD="password"

# Redis
export REDIS_HOST="localhost"
export REDIS_PORT="6379"
export REDIS_PASSWORD=""
export REDIS_DB="0"

# 节点默认并发权重（可选回退值）；推荐在「系统配置 → 执行并发 → 节点权重」按主机名设置，
# 系统配置中未登记的主机才回退到该值，默认 1.0
# export WEIGHT="1.0"

# 日志目录跟随应用目录；service.sh 会把该值传给 -Dlogging.file.path
export LOG_DIR="${APP_HOME:-/opt/app/addax-admin}/logs"

# 生产环境必须设置为独立强随机值（至少 32 字符，不可使用占位符或弱值）。
# deploy/install.sh 首次安装会自动生成 JWT_SECRET 与 ADDAX_SECRET_KEY 并设置 env.sh 权限为 600。
# 多节点部署时所有节点必须使用相同的 ADDAX_SECRET_KEY，并与数据库备份分开离线保管。
# export JWT_SECRET=""
# export ADDAX_SECRET_KEY=""
# 密钥轮换期旧主密钥（平时留空；轮换并执行 bin/service.sh rotate-secrets --apply 后清空）
# export ADDAX_SECRET_KEY_PREVIOUS=""
# 启动时是否自动迁移存量明文与旧密文（默认 false；推荐通过 bin/service.sh rotate-secrets --apply 离线执行）
# export ADDAX_SECRET_AUTO_MIGRATE="false"
# [已废弃] 仅用于存量 v1: 告警密文只读解密迁移；新写入统一使用 ADDAX_SECRET_KEY
# export ALERT_SECRET_KEY=""

# 其他可选覆盖
# export SERVER_PORT="50601"
# export SPRING_PROFILES_ACTIVE="prod"

# Java 运行时；发行包 install.sh 首次安装时会自动写入 JAVA_HOME 与 PATH
# export JAVA_HOME="/usr/lib/jvm/java-21-openjdk-amd64"
# export PATH="$JAVA_HOME/bin:$PATH"
