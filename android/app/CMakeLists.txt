cmake_minimum_required(VERSION 3.22)
project(geobaro LANGUAGES CXX)
set(core ../../src)
add_library(geobaro SHARED bridge.cpp ${core}/spatial_pressure.cpp
    ${core}/jma_stations.cpp ${core}/station_history.cpp)
target_include_directories(geobaro PRIVATE ${core})
target_compile_features(geobaro PRIVATE cxx_std_17)
