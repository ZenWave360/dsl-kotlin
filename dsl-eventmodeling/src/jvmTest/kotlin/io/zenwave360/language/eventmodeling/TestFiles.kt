package io.zenwave360.language.eventmodeling

import java.io.File

actual fun readTestFile(path: String): String = File("src/commonTest/resources", path).readText().replace("\r\n", "\n")
