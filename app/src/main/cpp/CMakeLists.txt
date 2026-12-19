cmake_minimum_required(VERSION 3.22.1)
project(opencad C)

# LibreDWG is cross-compiled for each ABI by scripts/build-libredwg.sh (run in GitHub Actions)
set(LRD ${CMAKE_CURRENT_SOURCE_DIR}/libredwg/${ANDROID_ABI})

add_library(redwg STATIC IMPORTED)
set_target_properties(redwg PROPERTIES IMPORTED_LOCATION ${LRD}/lib/libredwg.a)

add_library(opencad SHARED dwg_jni.c)
target_include_directories(opencad PRIVATE ${LRD}/include)
target_compile_definitions(opencad PRIVATE HAVE_CONFIG_H)
target_link_libraries(opencad redwg m log)
