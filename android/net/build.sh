#!/bin/bash
# 编译虚拟机网络程序 vmnet（main.go）：gvisor-tap-vsock 钉住的提交 + 它自带的 vendor 依赖，
# 用 NDK 编成安卓 arm64 可执行文件（cgo：域名解析走手机系统的解析器）→ ../.work/vmnet
# build.sh linux：编成 Linux arm64 静态程序（不用 cgo，Go 自己的解析器）→ ../.work/vmnet-linux，
# 云端测试的外层系统里用（qemu-test.sh NIC=1，R3）
# build.sh test：在本机跑 args_test.go（参数、帧日志不带网卡地址）、dns_patch_test.go（域名的两条路）、dhcp_patch_test.go（换多少网卡地址都给同一个 IP）
# 和 forward_test.go、wifi_test.go（转发真的通、换了网卡地址 DHCP 照给、反复断开重连：假客户机，不启动虚拟机）
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/../.work/net/gvisor-tap-vsock"
REPO=https://github.com/containers/gvisor-tap-vsock.git
COMMIT=3711fba6d1383bfb3be5d600ae17ea9cd3ffd31b
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"

if [ "$(git -C "$SRC" rev-parse HEAD 2>/dev/null)" != "$COMMIT" ]; then
  rm -rf "$SRC" && mkdir -p "$SRC"
  git -C "$SRC" init -q
  git -C "$SRC" fetch -q --depth 1 "$REPO" "$COMMIT"
  git -C "$SRC" checkout -q --detach FETCH_HEAD
fi
mkdir -p "$SRC/cmd/vmnet"
cp "$HERE/main.go" "$HERE/args.go" "$HERE/framelog.go" "$SRC/cmd/vmnet/"
cp "$HERE/stats_patch.go" "$SRC/pkg/virtualnetwork/vmnet_stats.go"
cp "$HERE/forward_patch.go" "$SRC/pkg/virtualnetwork/vmnet_forward.go"
cp "$HERE/dns_patch.go" "$SRC/pkg/services/dns/vmnet_dns.go"
cd "$SRC"
# 上游的 DNS 服务只问系统解析器：换成 dns_patch.go 里两条路的那个（改不到就停，免得悄悄退回去）
git checkout -q -- pkg/services/dns/dns.go
sed -i 's/return NewWithUpstreamResolver(udpConn, tcpLn, zones, upstream)$/return NewWithUpstreamResolver(udpConn, tcpLn, zones, newVmResolver(upstream))/' pkg/services/dns/dns.go
[ "$(grep -c 'newVmResolver(upstream)' pkg/services/dns/dns.go)" = 1 ] || { echo "dns.go 和预期的不一样，没接上 dns_patch.go" >&2; exit 1; }
# 上游按网卡地址分配 IP：换成 dhcp_patch.go 里固定给虚拟机 .2 的那个
cp "$HERE/dhcp_patch.go" "$SRC/pkg/services/dhcp/vmnet_dhcp.go"
git checkout -q -- pkg/services/dhcp/dhcp.go
sed -i 's/ip, err := ipPool.GetOrAssign(m.ClientHWAddr.String())$/ip, err := vmLease(m, reply)/' pkg/services/dhcp/dhcp.go
[ "$(grep -c 'vmLease(m, reply)' pkg/services/dhcp/dhcp.go)" = 1 ] || { echo "dhcp.go 和预期的不一样，没接上 dhcp_patch.go" >&2; exit 1; }
if [ "${1:-}" = test ]; then
  cp "$HERE/wifi_test.go" "$SRC/pkg/virtualnetwork/vmnet_wifi_test.go"
  cp "$HERE/dhcp_patch_test.go" "$SRC/pkg/services/dhcp/vmnet_dhcp_test.go"
  cp "$HERE/args_test.go" "$SRC/cmd/vmnet/"
  cp "$HERE/forward_test.go" "$SRC/pkg/virtualnetwork/vmnet_forward_test.go"
  cp "$HERE/dns_patch_test.go" "$SRC/pkg/services/dns/vmnet_dns_test.go"
  GOTOOLCHAIN=auto go test -mod=vendor -race -count=1 -v -run 'TestVmnet' ./cmd/vmnet ./pkg/virtualnetwork ./pkg/services/dns ./pkg/services/dhcp
  exit 0
fi
# go.mod 要求较新的 Go，GOTOOLCHAIN=auto 时会自动下载
if [ "${1:-}" = linux ]; then
  GOTOOLCHAIN=auto GOOS=linux GOARCH=arm64 CGO_ENABLED=0 \
    go build -mod=vendor -trimpath -ldflags "-s -w" -o "$HERE/../.work/vmnet-linux" ./cmd/vmnet
  ls -l "$HERE/../.work/vmnet-linux"
  exit 0
fi
GOTOOLCHAIN=auto GOOS=android GOARCH=arm64 CGO_ENABLED=1 \
  CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang" \
  go build -mod=vendor -trimpath -ldflags "-s -w" -o "$HERE/../.work/vmnet" ./cmd/vmnet
ls -l "$HERE/../.work/vmnet"
