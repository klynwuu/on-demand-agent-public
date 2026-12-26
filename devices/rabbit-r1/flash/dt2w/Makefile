# SPDX-License-Identifier: GPL-2.0
# Builds r1_dt2w.ko against a prepared Rabbit kernel tree. Run build.sh instead: it does this in
# Docker with the right compiler, kernel config and symbol versions.
obj-m := r1_dt2w.o

KDIR ?= /work/out
KMAKE = $(MAKE) -C $(KDIR) M=$(CURDIR) ARCH=arm64 LLVM=1 LLVM_IAS=1 CROSS_COMPILE=aarch64-linux-gnu-

all:
	$(KMAKE) modules

clean:
	$(KMAKE) clean
