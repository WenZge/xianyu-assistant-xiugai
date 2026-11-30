# Build from the supplied JAR; no Maven or Node.js compilation on the router.
# Ubuntu Jammy is compatible with this project's Playwright 1.40.0 driver.
FROM eclipse-temurin:21-jre-jammy

WORKDIR /app
ENV TZ=Asia/Shanghai \
    LANG=C.UTF-8 \
    PLAYWRIGHT_BROWSERS_PATH=/app/ms-playwright \
    JAVA_TOOL_OPTIONS="-Xms128m -Xmx512m -Dfile.encoding=UTF-8"

COPY app.jar /app/app.jar

# Use HTTPS when runner networks cannot reach Ubuntu mirrors on port 80.
# Cover both legacy .list files and deb822 .sources files.
RUN find /etc/apt -type f \( -name '*.list' -o -name '*.sources' \) \
       -exec sed -i \
       -e 's|http://archive.ubuntu.com/ubuntu|https://archive.ubuntu.com/ubuntu|g' \
       -e 's|http://security.ubuntu.com/ubuntu|https://security.ubuntu.com/ubuntu|g' {} + \
    && printf '%s\n' \
       'Acquire::Retries "3";' \
       'Acquire::http::Timeout "30";' \
       'Acquire::https::Timeout "30";' \
       'APT::Update::Error-Mode "any";' > /etc/apt/apt.conf.d/80-build-network
# Use the Playwright version inside this JAR to install matching Chromium.
RUN mkdir -p /app/dbdata /app/logs /app/ms-playwright \
    && java -Dloader.main=com.microsoft.playwright.CLI \
       -cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher \
       install --with-deps chromium \
    && rm -rf /var/lib/apt/lists/*

EXPOSE 12400
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
