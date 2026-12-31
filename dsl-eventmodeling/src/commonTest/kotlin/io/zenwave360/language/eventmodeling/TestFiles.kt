package io.zenwave360.language.eventmodeling

/** Reads a file under dsl-eventmodeling/src/commonTest/resources, with line endings normalized to `\n`. */
expect fun readTestFile(path: String): String
