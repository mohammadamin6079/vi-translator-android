# The PS Remote Play library: chiaki-ng's lib (the submodule in third-party/chiaki-ng, pinned to a
# release) and its Android JNI layer (jni/, from chiaki-ng's Android app, with VI Translator's
# package and no audio). Built by build.sh on Linux, once per ABI, with the NDK's toolchain.
cmake_minimum_required(VERSION 3.22)
project(vit-native C CXX)

set(CHIAKI_ENABLE_TESTS OFF CACHE BOOL "" FORCE)
set(CHIAKI_ENABLE_CLI OFF CACHE BOOL "" FORCE)
set(CHIAKI_ENABLE_GUI OFF CACHE BOOL "" FORCE)
set(CHIAKI_ENABLE_SETSU OFF CACHE STRING "" FORCE)
set(CHIAKI_ENABLE_ANDROID OFF CACHE BOOL "" FORCE)
set(CHIAKI_ENABLE_BOREALIS OFF CACHE BOOL "" FORCE)
set(CHIAKI_ENABLE_FFMPEG_DECODER OFF CACHE STRING "" FORCE)
set(CHIAKI_ENABLE_PI_DECODER OFF CACHE STRING "" FORCE)
set(CHIAKI_ENABLE_SPEEX OFF CACHE STRING "" FORCE)
set(CHIAKI_LIB_ENABLE_OPUS OFF CACHE BOOL "" FORCE)
set(CHIAKI_LIB_OPENSSL_EXTERNAL_PROJECT ON CACHE BOOL "" FORCE)
set(CHIAKI_LIB_JSONC_EXTERNAL_PROJECT ON CACHE BOOL "" FORCE)
set(CHIAKI_LIB_MINIUPNPC_EXTERNAL_PROJECT ON CACHE BOOL "" FORCE)
set(CHIAKI_ENABLE_STEAM_SHORTCUT OFF CACHE BOOL "" FORCE)
set(CHIAKI_ENABLE_STEAMDECK_NATIVE OFF CACHE STRING "" FORCE)

# Not the build machine's pkg-config: its libraries are for Linux, not Android (the external
# projects build json-c and miniupnpc for Android themselves). IGNORE: found, and false.
set(PKG_CONFIG_EXECUTABLE IGNORE CACHE FILEPATH "" FORCE)
set(libevent_DIR "${CMAKE_CURRENT_SOURCE_DIR}/cmake/libevent" CACHE PATH "" FORCE)

add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../third-party/chiaki-ng chiaki-ng)

add_library(chiaki-jni SHARED
        jni/chiaki-jni.c
        jni/log.c
        jni/video-decoder.c)
target_link_libraries(chiaki-jni chiaki-lib log mediandk android)
# 16 KB pages (Android 15 devices may use them)
target_link_options(chiaki-jni PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")

# USB capture cards that Android doesn't offer as a camera (the app's own USB video driver):
# libusb and libuvc (submodules in third-party/, pinned to releases), built here with their own
# file lists (their build systems look for a desktop libusb), and the JNI layer in uvc/. libusb
# never scans the USB bus (an app may not): Android's USB host API opens the card and gives its
# file descriptor, which libusb_wrap_sys_device uses.
set(LIBUSB_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../third-party/libusb)
add_library(vit-libusb STATIC
        ${LIBUSB_DIR}/libusb/core.c
        ${LIBUSB_DIR}/libusb/descriptor.c
        ${LIBUSB_DIR}/libusb/hotplug.c
        ${LIBUSB_DIR}/libusb/io.c
        ${LIBUSB_DIR}/libusb/sync.c
        ${LIBUSB_DIR}/libusb/strerror.c
        ${LIBUSB_DIR}/libusb/os/linux_usbfs.c
        ${LIBUSB_DIR}/libusb/os/events_posix.c
        ${LIBUSB_DIR}/libusb/os/threads_posix.c
        ${LIBUSB_DIR}/libusb/os/linux_netlink.c)
# (android/config.h: libusb's own configuration for Android)
target_include_directories(vit-libusb PRIVATE ${LIBUSB_DIR}/android ${LIBUSB_DIR}/libusb/os)
target_include_directories(vit-libusb PUBLIC ${LIBUSB_DIR}/libusb)
target_compile_options(vit-libusb PRIVATE -fvisibility=hidden -pthread -Wno-everything)
set_target_properties(vit-libusb PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_link_libraries(vit-libusb log)

set(LIBUVC_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../third-party/libuvc)
# (no frame-mjpeg.c: MJPEG is decoded by Android, not by libuvc's libjpeg)
add_library(vit-libuvc STATIC
        ${LIBUVC_DIR}/src/ctrl.c
        ${LIBUVC_DIR}/src/ctrl-gen.c
        ${LIBUVC_DIR}/src/device.c
        ${LIBUVC_DIR}/src/diag.c
        ${LIBUVC_DIR}/src/frame.c
        ${LIBUVC_DIR}/src/init.c
        ${LIBUVC_DIR}/src/stream.c
        ${LIBUVC_DIR}/src/misc.c)
# (uvc/include: libuvc_config.h, which libuvc's CMake would generate)
target_include_directories(vit-libuvc PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/uvc/include ${LIBUVC_DIR}/include)
target_compile_options(vit-libuvc PRIVATE -fvisibility=hidden -Wno-everything)
set_target_properties(vit-libuvc PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_link_libraries(vit-libuvc vit-libusb)

add_library(vit-uvc SHARED uvc/uvc-jni.c)
target_link_libraries(vit-uvc vit-libuvc vit-libusb log)
target_link_options(vit-uvc PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")

# A card's MJPEG decoded by Android straight into the GPU's surface (jpeg/: AImageDecoder, looked up at run time)
add_library(vit-jpeg SHARED jpeg/jpeg-jni.c)
target_link_libraries(vit-jpeg android log dl)
target_link_options(vit-jpeg PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
