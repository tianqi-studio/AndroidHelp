cmake_minimum_required(VERSION 3.22.1)
project(androidhelp_pty C)

# 生成 libpty_helper.so：
#   - NDK 默认以 PIE 可执行文件形式链接 add_executable 目标；
#   - 目标名与后缀保持 libpty_helper.so，便于随 APK 的 lib/<abi>/ 一起分发；
#   - 运行时由 App 复制到 /data/local/tmp/androidhelp/ 并赋 700 权限，
#     再通过 root(su -c) 或 Shizuku(newProcess) 以提权身份执行。
add_executable(pty_helper pty_helper.c)

target_compile_options(pty_helper PRIVATE
        -Wall -Wextra -Werror -O2 -fPIE)

target_link_options(pty_helper PRIVATE
        -pie -Wl,-z,noexecstack)

# NDK 工具链默认把可执行文件命名成 lib<name>.so 需要显式设置前缀/后缀
set_target_properties(pty_helper PROPERTIES
        PREFIX "lib"
        OUTPUT_NAME "pty_helper"
        SUFFIX ".so")

# 将可执行文件输出到固定目录，供 scripts/build_native.sh 复制到 jniLibs
set_target_properties(pty_helper PROPERTIES
        RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/../androidhelp-pty-bin")