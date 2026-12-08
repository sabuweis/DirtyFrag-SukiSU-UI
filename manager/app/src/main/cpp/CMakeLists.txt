
# For more information about using CMake with Android Studio, read the
# documentation: https://d.android.com/studio/projects/add-native-code.html

# Sets the minimum version of CMake required to build the native library.
cmake_minimum_required(VERSION 3.18.1)

project("kernelsu")

find_package(cxx REQUIRED CONFIG)

# DirtyFrag payload (exp.c / libcxx.S / bootstrap.c and the prebuilt .ko set)
# lives in src/main/jni. It is added before link_libraries so the carried-over
# targets keep exactly their original link set; the payload only ever links log.
add_subdirectory("${CMAKE_CURRENT_SOURCE_DIR}/../jni" "${CMAKE_CURRENT_BINARY_DIR}/dfroot")

link_libraries(cxx::cxx)

add_library(kernelsu
        SHARED
        jni.cc
        ksu.cc
        )

target_include_directories(kernelsu PRIVATE . ${CMAKE_CURRENT_SOURCE_DIR}/../../../../..)

find_library(log-lib log)

target_link_libraries(kernelsu ${log-lib})

add_library(adbroot SHARED adbroot.cc)
target_link_libraries(adbroot ${log-lib})
