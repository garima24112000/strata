# The image of scripts/lazyfs.sh (ADR-005, section 7): LazyFS 0.3.1 and a Java 21 runtime on Debian 11, one of the two systems LazyFS
# names as tested. Strata is not in it. Only building it needs the network.
FROM eclipse-temurin:21-jre-jammy@sha256:c49679030e6d840bd2ec87f6f0fe4bef44f788db4b80128c2b09f71563aa1a7f AS java

FROM debian:bullseye-slim@sha256:e5b6442dd2e9684cf5e87d8338b5968f3b348636fc0be6d7850a381e3731a2bd
# Debian 11 is out of support and its mirrors no longer have every file they list, so the packages come from Debian's own archive, as they
# were on a fixed day. Their signatures are checked; only the end of the lists' validity is not, because it has passed.
RUN printf 'deb http://snapshot.debian.org/archive/%s\n' 'debian/20260801T000000Z bullseye main' \
    'debian-security/20260801T000000Z bullseye-security main' >/etc/apt/sources.list \
  && apt-get -o Acquire::Check-Valid-Until=false -o Acquire::Retries=3 update \
  && apt-get -o Acquire::Retries=3 install -y --no-install-recommends ca-certificates cmake fuse3 g++ git libfuse3-dev make \
  && rm -rf /var/lib/apt/lists/*
# The commit of the tag 0.3.1.
RUN git clone --quiet https://github.com/dsrhaslab/lazyfs /lazyfs \
  && git -C /lazyfs checkout --quiet 045a0b3a1126725e693934e29d3ba15e08cc39ec \
  && cd /lazyfs/libs/libpcache && ./build.sh \
  && cd /lazyfs/lazyfs && ./build.sh \
  && test -x /lazyfs/lazyfs/build/lazyfs
COPY --from=java /opt/java/openjdk /opt/java
ENV LD_LIBRARY_PATH=/lazyfs/libs/libpcache/build
