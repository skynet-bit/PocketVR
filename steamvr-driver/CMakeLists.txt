cmake_minimum_required(VERSION 3.16)
project(driver_pocketvr LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

option(USE_REAL_OPENVR "Compile against Valve OpenVR SDK openvr_driver.h" OFF)
set(OPENVR_SDK_DIR "" CACHE PATH "Path to OpenVR SDK root (contains headers/openvr_driver.h)")

add_library(driver_pocketvr SHARED
    src/driver_pocketvr.cpp
    src/udp_tracking_receiver.cpp
)

target_include_directories(driver_pocketvr PRIVATE include)

if(USE_REAL_OPENVR)
    target_compile_definitions(driver_pocketvr PRIVATE USE_REAL_OPENVR=1)
    if(OPENVR_SDK_DIR)
        target_include_directories(driver_pocketvr PRIVATE "${OPENVR_SDK_DIR}/headers")
    endif()
endif()

find_package(Threads REQUIRED)
target_link_libraries(driver_pocketvr PRIVATE Threads::Threads)

if(WIN32)
    target_link_libraries(driver_pocketvr PRIVATE ws2_32)
endif()

set_target_properties(driver_pocketvr PROPERTIES
    PREFIX ""
    POSITION_INDEPENDENT_CODE ON
)
