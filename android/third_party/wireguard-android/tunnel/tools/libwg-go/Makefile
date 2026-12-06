# SPDX-License-Identifier: Apache-2.0
#
# Copyright © 2017-2025 WireGuard LLC. All Rights Reserved.

BUILDDIR ?= $(CURDIR)/build
DESTDIR ?= $(CURDIR)/out

NDK_GO_ARCH_MAP_x86 := 386
NDK_GO_ARCH_MAP_x86_64 := amd64
NDK_GO_ARCH_MAP_arm := arm
NDK_GO_ARCH_MAP_arm64 := arm64
NDK_GO_ARCH_MAP_mips := mipsx
NDK_GO_ARCH_MAP_mips64 := mips64x

comma := ,
CLANG_FLAGS := --target=$(TARGET) --sysroot=$(SYSROOT)
export CGO_CFLAGS := $(CLANG_FLAGS) $(subst -mthumb,-marm,$(CFLAGS))
export CGO_LDFLAGS := $(CLANG_FLAGS) $(patsubst -Wl$(comma)--build-id=%,-Wl$(comma)--build-id=none,$(LDFLAGS)) -Wl,-soname=libwg-go.so
export GOARCH := $(NDK_GO_ARCH_MAP_$(ANDROID_ARCH_NAME))
export GOOS := android
export CGO_ENABLED := 1

GO_VERSION := 1.27.4
GO_PLATFORM := $(shell uname -s | tr '[:upper:]' '[:lower:]')-$(NDK_GO_ARCH_MAP_$(shell uname -m))
GO_TARBALL := go$(GO_VERSION).$(GO_PLATFORM).tar.gz
GO_HASH_darwin-amd64 := 2b799377704ef12db39bd254995d5c348c9cc8d86562ca817724390e56c38f43
GO_HASH_darwin-arm64 := 91a44a2b8a716600ad94a4f143e156116620db8828086a6e3602291be9bd0bb4
GO_HASH_linux-amd64 := 7226736c2339719cda28fbf3a54d71aa63bcefe376e98cef00034268dab24840

default: $(DESTDIR)/libwg-go.so

$(GRADLE_USER_HOME)/caches/golang/$(GO_TARBALL):
	mkdir -p "$(dir $@)"
	flock "$@.lock" -c ' \
	[ -f "$@" ] && exit 0; \
	curl -o "$@.tmp" "https://dl.google.com/go/$(GO_TARBALL)" && \
	echo "$(GO_HASH_$(GO_PLATFORM))  $@.tmp" | sha256sum -c && \
	mv "$@.tmp" "$@"'

$(BUILDDIR)/go-$(GO_VERSION)/.prepared: $(GRADLE_USER_HOME)/caches/golang/$(GO_TARBALL)
	mkdir -p "$(dir $@)"
	flock "$@.lock" -c ' \
	[ -f "$@" ] && exit 0; \
	tar -C "$(dir $@)" --strip-components=1 -xzf "$^" && \
	patch -p1 -f -N -r- -d "$(dir $@)" < goruntime-go1.27.4-boottime.diff && \
	touch "$@"'

# FuzeVPN: libwg-go.so links Xray-core with xray-udp-queue.patch, which
# tools/build_wireguard_native.ps1 of the FuzeVPN repository applies to the
# vendored module (go mod vendor, go build -mod=vendor -overlay). A plain
# module build here would link the unpatched Xray-core: this target refuses,
# before any Go download, instead of producing another library.
$(DESTDIR)/libwg-go.so:
	@echo 'libwg-go.so: this Makefile does not apply xray-udp-queue.patch to Xray-core.' >&2
	@echo 'Build libwg-go.so with tools/build_wireguard_native.ps1 (FuzeVPN repository).' >&2
	@exit 1

.DELETE_ON_ERROR:
