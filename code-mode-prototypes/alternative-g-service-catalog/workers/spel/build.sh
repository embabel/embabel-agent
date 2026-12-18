#!/bin/sh
# Assemble a flat, read-only worker directory from the prototype's resolved artifacts.
set -eu
here=$(CDPATH='' cd "$(dirname "$0")" && pwd)
out=${1:?"usage: build.sh EMPTY_OUTPUT_DIRECTORY"}
repo=${MAVEN_REPO_LOCAL:-"$HOME/.m2/repository"}
mkdir -p "$out"
if [ -n "$(ls -A "$out")" ]; then
    echo "Expected an empty worker output directory" >&2
    exit 1
fi

copy_jar() {
    jar="$2-$3.jar"
    source="$repo/$1/$2/$3/$jar"
    if [ -n "${CLASSPATH:-}" ]; then
        source=$(printf '%s\n' "$CLASSPATH" | tr ':' '\n' | awk -F / -v name="$jar" '$NF == name { print; exit }')
    fi
    if [ ! -f "$source" ]; then
        echo "Missing $jar in the selected classpath or Maven repository" >&2
        exit 1
    fi
    cp "$source" "$out/$jar"
}

copy_jar org/springframework spring-core 7.0.9
copy_jar org/springframework spring-expression 7.0.9
copy_jar commons-logging commons-logging 1.3.6
copy_jar tools/jackson/core jackson-core 3.1.7
copy_jar tools/jackson/core jackson-databind 3.1.7
copy_jar com/fasterxml/jackson/core jackson-annotations 2.21
javac --release 21 -proc:none -cp "$out/*" -d "$out" "$here/SpelWorker.java"
