cmake_minimum_required(VERSION 3.22.1)
project(pitwall_hud_swappy LANGUAGES CXX)
# The upstream Prefab package contains shared and static Swappy modules.
# Its shared module requires libc++; Gradle must select the same runtime
# before Prefab resolves the package, not merely inside this CMake file.
if(NOT ANDROID_STL STREQUAL "c++_shared")
    message(FATAL_ERROR "Pinned Swappy Prefab requires ANDROID_STL=c++_shared")
endif()
find_package(games-frame-pacing REQUIRED CONFIG)
add_library(pitwall_hud_swappy SHARED hud_swappy.cpp)
target_compile_features(pitwall_hud_swappy PRIVATE cxx_std_17)
# Debug and minified proofs compare exact packaged native bytes. Normalize
# the proof bridge optimization/debug macros across CMake build types;
# Java/Kotlin debuggability and R8 settings remain independent.
target_compile_options(pitwall_hud_swappy PRIVATE -O2 -g0)
target_compile_definitions(pitwall_hud_swappy PRIVATE NDEBUG)
# Fail during the later proof build if the pinned AAR does not expose the
# actual expected static Prefab target; never substitute a dummy library.
if(NOT TARGET games-frame-pacing::swappy_static)
    message(FATAL_ERROR "Pinned frame-pacing AAR has no swappy_static Prefab target")
endif()
target_link_libraries(pitwall_hud_swappy PRIVATE games-frame-pacing::swappy_static android EGL log dl GLESv2)
