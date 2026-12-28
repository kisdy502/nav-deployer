# ============ 前端阶段：Node 构建 Vue3 前端 ============
FROM node:22-alpine AS frontend
WORKDIR /web

# 先只拷贝依赖清单安装，利用 Docker 层缓存加速重复构建
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci

# 再拷贝源码构建（产出 frontend/dist，vue-tsc 类型检查 + vite 产物）
COPY frontend ./
RUN npm run build

# ============ 构建阶段：用 Maven 镜像编译打包 ============
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build

# 先只拷贝 parent + 各模块 pom 下载依赖，利用 Docker 层缓存加速重复构建
# 模块 = 限界上下文（common/user/task/map/robot-gateway/rms/app），依赖顺序由 Maven reactor 自动排序
COPY pom.xml .
COPY modules/common/pom.xml modules/common/
COPY modules/user/pom.xml modules/user/
COPY modules/task/pom.xml modules/task/
COPY modules/map/pom.xml modules/map/
COPY modules/robot-gateway/pom.xml modules/robot-gateway/
COPY modules/rms/pom.xml modules/rms/
COPY modules/app/pom.xml modules/app/
# 私有依赖（com.zioneer.robotmanager）在 artifactory 且匿名读 401：settings 经 build secret 注入
# （模板 docker/maven-settings.example.xml -> 实际 docker/maven-settings.local.xml，不入 git）；
# required=false 兼容无私仓需求的构建方（缺 secret 时行为同旧版，只走 central）
RUN --mount=type=secret,id=maven_settings,required=false \
    sh -c 'if [ -f /run/secrets/maven_settings ]; then mkdir -p /root/.m2 && cp /run/secrets/maven_settings /root/.m2/settings.xml; fi && mvn -B dependency:go-offline'

# 再拷贝各模块源码（源码变更时不会重新下载依赖）
COPY modules/common/src modules/common/src
COPY modules/user/src modules/user/src
COPY modules/task/src modules/task/src
COPY modules/map/src modules/map/src
COPY modules/robot-gateway/src modules/robot-gateway/src
COPY modules/rms/src modules/rms/src
COPY modules/app/src modules/app/src

# 前端产物替换占位 static（镜像自带完整 UI，8083 直接可访问）
RUN rm -rf modules/app/src/main/resources/static/*
COPY --from=frontend /web/dist ./modules/app/src/main/resources/static
RUN mvn -B package -DskipTests

# ============ 运行阶段：只需 JRE，镜像更小 ============
FROM eclipse-temurin:21-jre-noble
WORKDIR /app

# 非 root 用户运行，更安全
# data/rms-templates：RMS 任务模板落盘目录（rms.template_dir 默认 data/rms-templates，
# compose 挂命名卷持久化——预建并赋权，防挂卷后目录为 root 属主导致 spring 用户写不进）
RUN groupadd -r spring && useradd -r -g spring spring \
    && mkdir -p /app/logs /app/data/rms-templates && chown -R spring:spring /app

COPY --from=build /build/modules/app/target/*.jar app.jar

# 仓库 data/rms-templates 预置为种子目录；命名卷非空时 Docker 不会用镜像内容回填，
# 由入口 cp -n 只补卷里缺失的模板（运行期经 task_template/add 下发/更新的版本不动）
COPY --chown=spring:spring data/rms-templates /app/rms-templates-seed

# 容器内 JVM 按内存百分比自适应堆大小
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -Duser.timezone=Asia/Shanghai"

# 容器固定 local profile（连接值仍由 compose/k8s 环境变量覆盖）；否则会继承 application.yaml 默认的 dev
ENV SPRING_PROFILES_ACTIVE=local

EXPOSE 8083

USER spring
# GNU cp 无 -r 时会静默跳过 "src/." 目录（BSD 写法陷阱），必须 cp -rn
ENTRYPOINT ["sh", "-c", "cp -rn /app/rms-templates-seed/. /app/data/rms-templates/ >/dev/null 2>&1 || true; exec java $JAVA_OPTS -jar /app/app.jar"]
