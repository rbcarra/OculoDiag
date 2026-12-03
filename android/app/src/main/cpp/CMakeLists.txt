# libusb + libuvc + ponte JNI numa biblioteca só (liboculouvc.so).
# As fontes são baixadas na configuração (versões fixas).
cmake_minimum_required(VERSION 3.18.1)
project(oculouvc C)

include(FetchContent)
FetchContent_Declare(libusb
    URL https://github.com/libusb/libusb/archive/refs/tags/v1.0.27.tar.gz)
FetchContent_Declare(libuvc
    URL https://github.com/libuvc/libuvc/archive/refs/tags/v0.0.7.tar.gz)
FetchContent_GetProperties(libusb)
if(NOT libusb_POPULATED)
    FetchContent_Populate(libusb)
endif()
FetchContent_GetProperties(libuvc)
if(NOT libuvc_POPULATED)
    FetchContent_Populate(libuvc)
endif()

set(USB ${libusb_SOURCE_DIR})
set(UVC ${libuvc_SOURCE_DIR})

# libuvc_config.h (normalmente gerado pelo CMake do libuvc; sem JPEG: o
# MJPEG é decodificado pelo OpenCV no lado Java)
set(GEN ${CMAKE_CURRENT_BINARY_DIR}/gen)
file(WRITE ${GEN}/libuvc/libuvc_config.h
"#ifndef LIBUVC_CONFIG_H
#define LIBUVC_CONFIG_H
#define LIBUVC_VERSION_MAJOR 0
#define LIBUVC_VERSION_MINOR 0
#define LIBUVC_VERSION_PATCH 7
#define LIBUVC_VERSION_STR \"0.0.7\"
#define LIBUVC_VERSION_INT ((0 << 16) | (0 << 8) | (7))
#define LIBUVC_VERSION_GTE(major, minor, patch) (LIBUVC_VERSION_INT >= (((major) << 16) | ((minor) << 8) | (patch)))
#endif
")

add_library(oculouvc SHARED
    uvc_jni.c
    ${USB}/libusb/core.c
    ${USB}/libusb/descriptor.c
    ${USB}/libusb/hotplug.c
    ${USB}/libusb/io.c
    ${USB}/libusb/sync.c
    ${USB}/libusb/strerror.c
    ${USB}/libusb/os/linux_usbfs.c
    ${USB}/libusb/os/events_posix.c
    ${USB}/libusb/os/threads_posix.c
    ${USB}/libusb/os/linux_netlink.c
    ${UVC}/src/ctrl.c
    ${UVC}/src/ctrl-gen.c
    ${UVC}/src/device.c
    ${UVC}/src/diag.c
    ${UVC}/src/frame.c
    ${UVC}/src/init.c
    ${UVC}/src/stream.c
    ${UVC}/src/misc.c
)

target_include_directories(oculouvc PRIVATE
    ${USB}/android          # config.h do libusb para Android
    ${USB}/libusb
    ${USB}/libusb/os
    ${GEN}
    ${UVC}/include
)

# 16 transferências isócronas por câmera (o padrão do libuvc é 100): duas
# câmeras com 100 cada passam do limite de memória do usbfs (16 MB).
target_compile_definitions(oculouvc PRIVATE LIBUVC_NUM_TRANSFER_BUFS=16)
target_compile_options(oculouvc PRIVATE
    -pthread -O2
    -Wno-error=implicit-function-declaration
    -Wno-error=int-conversion
    -Wno-error=incompatible-pointer-types
    -Wno-unused-parameter)

find_library(log-lib log)
target_link_libraries(oculouvc ${log-lib})
