#!/bin/bash
# 在 x86_64 无 KVM 环境下用自带 QEMU 纯软件模拟启动 arm64 Android 10 镜像。
# 关键：原生 emulator launcher 有跨架构检查 + ranchu 无 PCI 却强加 hda 声卡，
# 直接用 QEMU 二进制 + -avd-arch arm64 绕过检查，-machine type=virt 消掉 hda 致命错误。
set -e
QEMU=/opt/android-sdk/emulator/qemu/linux-x86_64/qemu-system-aarch64-headless
export LD_LIBRARY_PATH=/opt/android-sdk/emulator/lib64:/opt/android-sdk/emulator/lib64/qt/lib:$LD_LIBRARY_PATH
export ANDROID_SDK_ROOT=/opt/android-sdk
export ANDROID_HOME=/opt/android-sdk
export VK_ICD_FILENAMES=/opt/android-sdk/emulator/lib64/vulkan/lvp_icd.json

# 补齐 emulator 期望但缺失的 vulkan 库路径（ICD 加载必需）
mkdir -p /opt/android-sdk/emulator/qemu/linux-x86_64/lib64
[ -e /opt/android-sdk/emulator/qemu/linux-x86_64/lib64/vulkan ] || \
  ln -sfn /opt/android-sdk/emulator/lib64/vulkan /opt/android-sdk/emulator/qemu/linux-x86_64/lib64/vulkan
mkdir -p /opt/android-sdk/emulator/qemu/linux-x86_64/lib/qemu/lib64
[ -e /opt/android-sdk/emulator/qemu/linux-x86_64/lib/qemu/lib64/vulkan ] || \
  ln -sfn /opt/android-sdk/emulator/lib64/vulkan /opt/android-sdk/emulator/qemu/linux-x86_64/lib/qemu/lib64/vulkan

exec $QEMU -avd rikka29arm -avd-arch arm64 -no-snapshot-load -no-audio -no-qt \
  -qemu -machine type=virt
