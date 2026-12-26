# zvec JNI shim（PyAssist 向量库引擎）。预编译库 libzvec_c_api.so 在 ../jniLibs/arm64-v8a/
# （不入库，从 https://github.com/alibaba/zvec/releases 的 zvec-sdk-android-arm64.zip 解压，锁定 v0.7.0）
cmake_minimum_required(VERSION 3.22.1)
project(zvec_jni CXX)

add_library(zvec_c_api SHARED IMPORTED)
set_target_properties(zvec_c_api PROPERTIES
    IMPORTED_LOCATION ${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libzvec_c_api.so)

add_library(zvec_jni SHARED zvec_jni.cpp)
target_include_directories(zvec_jni PRIVATE include)
target_compile_features(zvec_jni PRIVATE cxx_std_17)
target_link_libraries(zvec_jni zvec_c_api log)
