package com.example.universalviewer

enum class FileType {
    IMAGE,
    VIDEO,
    AUDIO,
    PDF,
    HTML,
    MARKDOWN,
    JSON,
    CSV,
    CODE,
    TEXT,
    /** Plain `.zip` (and anything else that is only a container). */
    ZIP,
    /** `.cbz` comic archive. */
    COMIC,
    /** DOCX/XLSX/PPTX/ODF/RTF and the legacy binary Office formats. */
    OFFICE,
    /** ZIP-based packages that are not browsed as folders by default: EPUB, APK, JAR. */
    PACKAGE,
    /** Archives this build cannot open (7z, tar, gz, rar, cbr ...). */
    ARCHIVE_OTHER,
    UNKNOWN
}
