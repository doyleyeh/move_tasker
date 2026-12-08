cmake_minimum_required(VERSION 3.22.1)
project(movetasker_files C)

add_library(movetasker_files SHARED rename.c)
target_link_options(movetasker_files PRIVATE "-Wl,-z,max-page-size=16384")
