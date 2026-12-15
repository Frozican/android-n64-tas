cmake_minimum_required(VERSION 3.22.1)
project(tas)
add_library(tas SHARED tas.c)
target_link_libraries(tas dl log android EGL GLESv3)
