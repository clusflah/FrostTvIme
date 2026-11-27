cmake_minimum_required(VERSION 3.18)
project("frost_rime_jni")

add_library(librime SHARED IMPORTED)
set_target_properties(librime PROPERTIES IMPORTED_LOCATION
    ${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/librime.so)

add_library(frost_rime SHARED rime_jni.cpp)
target_include_directories(frost_rime PRIVATE ${CMAKE_SOURCE_DIR}/include)
target_link_options(frost_rime PRIVATE "-Wl,-z,max-page-size=16384")

find_library(log-lib log)
target_link_libraries(frost_rime librime ${log-lib})
