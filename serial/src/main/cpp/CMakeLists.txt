cmake_minimum_required(VERSION 3.22.1)
project(treadmill_serial C)

add_library(treadmill_serial SHARED serial_port.c)
target_link_libraries(treadmill_serial log)
