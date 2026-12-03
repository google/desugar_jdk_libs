load("@rules_java//java:defs.bzl", "java_import", "java_library")

package(default_visibility = ["//:__subpackages__"])

java_library(
    name = "fs",
    srcs = glob(["*.java"]),
    javacopts = [
        "-source 11",
        "-target 11",
    ],
    deps = [
        ":android_jar_neverlink",
        "//jdk11/src/libcore:libcore_addon",
    ],
)

# The Android APIs are provided by the device: neverlink keeps android.* off the runtime classpath
# of dependents, so it is neither packaged into the library jars nor visible to host JVM tests.
java_import(
    name = "android_jar_neverlink",
    jars = ["//:android_jar"],
    neverlink = True,
    visibility = ["//visibility:private"],
)
