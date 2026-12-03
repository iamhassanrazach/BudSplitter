cmake_minimum_required(VERSION 3.22.1)

project("babyaware")

# Oboe (Google's audio library) arrives through Gradle's "prefab" feature.
find_package(oboe REQUIRED CONFIG)

add_library(${CMAKE_PROJECT_NAME} SHARED
        native-lib.cpp)

target_compile_features(${CMAKE_PROJECT_NAME} PRIVATE cxx_std_17)

# Google Play requires native libraries to support 16 KB memory pages.
target_link_options(${CMAKE_PROJECT_NAME} PRIVATE "-Wl,-z,max-page-size=16384")

target_link_libraries(${CMAKE_PROJECT_NAME}
        oboe::oboe
        android
        log)
