# SPDX-License-Identifier: GPL-2.0
# Build environment for r1_dt2w.ko: the same compiler as Rabbit's kernel (clang/LLD 11.0.1).
# Debian 11 has left the main mirrors, so the Debian archive is used.
FROM debian:bullseye
RUN printf '%s\n' \
      'deb http://archive.debian.org/debian bullseye main' \
      'deb http://archive.debian.org/debian-security bullseye-security main' \
      'deb http://archive.debian.org/debian bullseye-updates main' > /etc/apt/sources.list \
 && rm -f /etc/apt/sources.list.d/* \
 && apt-get -o Acquire::Check-Valid-Until=false update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      clang-11 lld-11 llvm-11 make bc bison flex libssl-dev libelf-dev python3 cpio kmod perl \
      git ca-certificates file binutils xz-utils gzip rsync qemu-system-arm busybox-static \
 && rm -rf /var/lib/apt/lists/*
ENV PATH=/usr/lib/llvm-11/bin:$PATH
