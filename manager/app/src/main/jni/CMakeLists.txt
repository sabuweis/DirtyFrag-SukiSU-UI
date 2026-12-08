cmake_minimum_required(VERSION 3.22)
project(dfroot)
enable_language(ASM)

set(JNI_DIR ${CMAKE_CURRENT_SOURCE_DIR})

# ---------------------------------------------------------------------------
# applicationId injection.
#
# DirtyFrag 1.15 hardcoded /data/user_de/0/df.root in three places (the ksud
# staging path, the prefs file the module reads, and the bootstrap path the
# shellcode execve()s). This manager ships as its own package, so those paths
# are derived from the single value gradle passes in as DF_MANAGER_PACKAGE.
# Nothing else about the payload is parameterised: offsets, ko payloads, the
# .incbin list and the exploit ordering stay exactly as shipped.
# ---------------------------------------------------------------------------
if(NOT DEFINED DF_MANAGER_PACKAGE OR DF_MANAGER_PACKAGE STREQUAL "")
    set(DF_MANAGER_PACKAGE "com.lipeile.DfkiSU")
endif()
set(DF_APP_DATA_DIR "/data/user_de/0/${DF_MANAGER_PACKAGE}")
set(DF_BOOTSTRAP_PATH "${DF_APP_DATA_DIR}/bootstrap")

set(DF_GEN_DIR "${CMAKE_CURRENT_BINARY_DIR}/generated")
file(MAKE_DIRECTORY "${DF_GEN_DIR}")
configure_file("${JNI_DIR}/dfroot_config.h.in"  "${DF_GEN_DIR}/dfroot_config.h"  @ONLY)
configure_file("${JNI_DIR}/dfroot_paths.inc.in" "${DF_GEN_DIR}/dfroot_paths.inc" @ONLY)
message(STATUS "dfroot: manager package = ${DF_MANAGER_PACKAGE}")

# .include and .incbin are assembler directives, not preprocessor ones: the
# driver's -I never reaches them, so the assembler needs its own search path.
set(DF_ASM_INCLUDE "-Wa,-I${JNI_DIR} -Wa,-I${DF_GEN_DIR}")

set(CMAKE_ASM_FLAGS "${CMAKE_ASM_FLAGS} -I${JNI_DIR} -I${DF_GEN_DIR} ${DF_ASM_INCLUDE}")
# The manager's shared flags force -std=c2x for its own C sources. exp.c carries
# two file-scope asm(".incbin ...") statements - a GNU extension - and under C23
# clang treats the bare `asm` keyword as an identifier, so those two blobs fail
# to assemble with "expected parameter declarator". Appending gnu11 here wins
# over the inherited flag because it comes later on the command line, and it
# keeps exp.c byte-identical to DirtyFrag 1.15.
set(CMAKE_C_FLAGS   "${CMAKE_C_FLAGS} -I${JNI_DIR} -I${DF_GEN_DIR} ${DF_ASM_INCLUDE} -fno-stack-protector -fomit-frame-pointer -std=gnu11")

set(SPLICEHELPER "${JNI_DIR}/splicehelper")

# Ninja resolves a relative .incbin against the directory it was started in, and
# that is not jni/. Symlink the payload next to every plausible working directory
# instead of rewriting exp.c: the ABI build dir, and this file's own binary dir
# one level down (add_subdirectory gives the object compile a cwd there).
set(DF_STAGE_DIRS "${CMAKE_BINARY_DIR}" "${CMAKE_CURRENT_BINARY_DIR}")
list(REMOVE_DUPLICATES DF_STAGE_DIRS)
foreach(stage_dir IN LISTS DF_STAGE_DIRS)
    foreach(link_name ko splicehelper)
        if(NOT EXISTS "${stage_dir}/${link_name}")
            # create_symlink does not require the target to exist yet, which
            # matters for splicehelper: the build produces it, nothing checks it in.
            execute_process(
                COMMAND "${CMAKE_COMMAND}" -E create_symlink
                        "${JNI_DIR}/${link_name}" "${stage_dir}/${link_name}"
                OUTPUT_QUIET ERROR_QUIET)
        endif()
    endforeach()
endforeach()
add_custom_command(
    OUTPUT "${SPLICEHELPER}"
    COMMAND "${CMAKE_C_COMPILER}"
            --target=${CMAKE_C_COMPILER_TARGET}
            --sysroot=${CMAKE_SYSROOT}
            "${JNI_DIR}/splicehelper.c"
            -o "${SPLICEHELPER}"
            -nodefaultlibs -nostartfiles -ffreestanding -static
    COMMAND "${CMAKE_STRIP}" "${SPLICEHELPER}"
    DEPENDS "${JNI_DIR}/splicehelper.c"
    COMMENT "Building splicehelper"
)
add_custom_target(splicehelper_bin DEPENDS "${SPLICEHELPER}")

set(KO_FILES
    "${JNI_DIR}/ko/dfroot-android12-5.10.ko"
    "${JNI_DIR}/ko/dfroot-android13-5.10.ko"
    "${JNI_DIR}/ko/dfroot-android13-5.15.ko"
    "${JNI_DIR}/ko/dfroot-android14-5.15.ko"
    "${JNI_DIR}/ko/dfroot-android14-6.1.ko"
    "${JNI_DIR}/ko/dfroot-android15-6.6.ko"
    "${JNI_DIR}/ko/dfroot-android16-6.12.ko"
    "${JNI_DIR}/ko/dfroot-android17-6.18.ko"
)

# AGP only packages lib*.so, so the executable is named libdfroot.so and lands
# in the APK's native lib dir. The app execs it from nativeLibraryDir, which is
# executable (app data dir is not).
add_executable(dfroot exp.c libcxx.S elf_parser.c)
add_dependencies(dfroot splicehelper_bin)
set_source_files_properties(exp.c elf_parser.c PROPERTIES COMPILE_OPTIONS "-std=gnu11")
set_target_properties(dfroot PROPERTIES
    PREFIX "lib"
    SUFFIX ".so"
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}")

set_source_files_properties(exp.c PROPERTIES
    OBJECT_DEPENDS "${KO_FILES};${SPLICEHELPER}")

target_link_libraries(dfroot log)
target_link_options(dfroot PRIVATE -Wl,-z,max-page-size=16384)

add_executable(bootstrap bootstrap.c)
set_source_files_properties(bootstrap.c PROPERTIES COMPILE_OPTIONS "-std=gnu11")
set_target_properties(bootstrap PROPERTIES
    PREFIX "lib"
    SUFFIX ".so"
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}")
target_link_options(bootstrap PRIVATE -Wl,-z,max-page-size=16384)
