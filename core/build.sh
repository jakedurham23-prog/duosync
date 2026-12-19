#!/bin/sh
# Compiles the shared core + tests with the Kotlin compiler bundled in Gradle (no downloads needed).
set -e
L=/opt/gradle-8.14.3/lib
CP=$(ls $L/*.jar | tr '\n' ':')
rm -rf out && mkdir out
java -cp "$CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 11 \
  -cp $L/kotlin-stdlib-2.0.21.jar -d out src test 2>&1 | grep -v "Picked up" || true
