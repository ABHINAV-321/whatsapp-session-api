cmake_minimum_required(VERSION 3.22.1)
project(node-bridge)

# libnode.so (digidem nodejs-mobile Node 24) is fetched by
# scripts/fetch-nodejs-mobile.sh into src/main/jniLibs/<abi>/ so AGP also
# packages it into the APK next to libnode-bridge.so.
add_library(libnode SHARED IMPORTED)
set_target_properties(libnode PROPERTIES IMPORTED_LOCATION
    ${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libnode.so)

add_library(node-bridge SHARED node_bridge.cpp)
target_compile_features(node-bridge PRIVATE cxx_std_17)
target_link_libraries(node-bridge libnode log android)
