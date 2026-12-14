# 多阶段构建：第一阶段编译打包，第二阶段只带运行时
#   docker build -t ai-gateway:0.1.0 .
#   国内网络可加 --build-arg MAVEN_MIRROR_URL=https://maven.aliyun.com/repository/public
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
ARG MAVEN_MIRROR_URL=""
COPY pom.xml docker/settings-mirror.xml ./
RUN if [ -n "$MAVEN_MIRROR_URL" ]; then mkdir -p /root/.m2 && cp settings-mirror.xml /root/.m2/settings.xml; fi \
    && mvn -B -q dependency:go-offline
COPY src ./src
# 单元测试需要 Redis（见 README），镜像构建阶段只编译打包
RUN mvn -B -q -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/target/ai-gateway-0.1.0.jar app.jar
EXPOSE 8090
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "app.jar"]
