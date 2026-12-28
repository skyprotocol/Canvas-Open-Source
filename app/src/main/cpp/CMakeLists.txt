cmake_minimum_required(VERSION 3.18.1)

set(CMAKE_BUILD_TYPE Release)

if(CMAKE_BUILD_TYPE STREQUAL "Release")
        set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O3 -flto -fuse-linker-plugin -finline-functions -fomit-frame-pointer -falign-functions -falign-jumps")
        set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O3 -flto -fuse-linker-plugin -finline-functions -fomit-frame-pointer -falign-functions -falign-jumps")
endif()

project("imgui")

add_library(ktx_read SHARED IMPORTED)
set_target_properties(ktx_read PROPERTIES IMPORTED_LOCATION ${CMAKE_SOURCE_DIR}/Utils/ktx/libktx_read.so)

file(GLOB CPP_FILES CONFIGURE_DEPENDS
        ${CMAKE_CURRENT_SOURCE_DIR}/Core/**/*.cpp
        ${CMAKE_CURRENT_SOURCE_DIR}/Core/**/*.c
        ${CMAKE_CURRENT_SOURCE_DIR}/Utils/**/*.cpp
        ${CMAKE_CURRENT_SOURCE_DIR}/Utils/**/*.c
        ${CMAKE_CURRENT_SOURCE_DIR}/Utils/KittyMemory/KittyMemory/*.cpp
)

add_library(
        local_enet
        STATIC
        ThirdParty/enet.c
)
target_include_directories(local_enet PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/ThirdParty)
target_compile_definitions(local_enet PUBLIC HAS_FCNTL=1 HAS_POLL=1 HAS_GETADDRINFO=1 HAS_GETNAMEINFO=1 HAS_GETHOSTBYNAME_R=1 HAS_GETHOSTBYADDR_R=1 HAS_INET_PTON=1 HAS_INET_NTOP=1 HAS_MSGHDR_FLAGS=1 HAS_SOCKLEN_T=1)
target_compile_options(local_enet PRIVATE -w)

add_library(
        ciphered
        SHARED
        main.cpp
        ${CPP_FILES}
        LocalEnetServer.cpp
        scroll.cpp
        Core/imgui/backends/imgui_impl_opengl3.cpp
        Utils/imgui_androidbk/androidbk.cpp
)

target_include_directories(
        ciphered PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/Utils
        ${CMAKE_CURRENT_SOURCE_DIR}/Utils/KittyMemory
        ${CMAKE_CURRENT_SOURCE_DIR}/Core/imgui
        ${CMAKE_CURRENT_SOURCE_DIR}/Core
)

target_compile_options(ciphered PUBLIC $<$<COMPILE_LANGUAGE:CXX>:-Werror -std=c++17 -Wno-error=c++11-narrowing  -Wall>)
target_compile_options(ciphered PUBLIC -w -s -Wno-error=format-security -fpermissive -fexceptions)

if (NOT kNO_KEYSTONE)
        set(keystone ${CMAKE_CURRENT_SOURCE_DIR}/Utils/KittyMemory/KittyMemory/Deps/Keystone/libs-android/arm64-v8a/libkeystone.a)
        target_link_libraries(ciphered ${keystone})
endif()

find_package(shadowhook REQUIRED CONFIG)

target_link_libraries(
        ciphered
        local_enet
        ktx_read
        log
        GLESv3
        EGL
        android
        z
        shadowhook::shadowhook
)