package com.personalserver.app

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
    /** `.7z` archive: browsed and extracted like a ZIP (see ArchiveViewerActivity). Multi-part and other formats are not. */
    SEVEN_Z,
    /** `.cbz` comic archive. */
    COMIC,
    /** DOCX/XLSX/PPTX/ODF/RTF and the legacy binary Office formats. */
    OFFICE,
    /** ZIP-based packages that are not browsed as folders by default: EPUB, APK, JAR. */
    PACKAGE,
    /** 3D models: glTF/GLB, OBJ, STL, PLY, Collada (DAE), 3MF and FBX. Shown in the 3D viewer (see ModelViewerActivity). */
    MODEL_3D,
    /** Archives this build cannot open (tar, gz, rar, cbr, cb7 ...). */
    ARCHIVE_OTHER,
    UNKNOWN
}
