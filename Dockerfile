# Runtime image with the prebuilt distribution
# Run `./gradlew distTar -Pversion=<ver>` before `docker build` to produce the archive
FROM eclipse-temurin:8-jre

ARG VER
LABEL name="wsl-socks" version="${VER}"

# ADD unpacks the local tar archive into /usr/local, keep ADD here: COPY would not extract it
ADD build/distributions/wsl-socks-${VER}.tar /usr/local/
RUN ln -nfs /usr/local/wsl-socks-${VER} /usr/local/wsl-socks

ENTRYPOINT ["/usr/local/wsl-socks/bin/wsl-socks"]
