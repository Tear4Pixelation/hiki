package io.hiki.app.files

import androidx.compose.ui.graphics.vector.ImageVector
import io.hiki.app.icons.FileSymbols
import io.hiki.core.files.FileType

/** The icon of a file's type (docs/ui-files.md "Types"). */
internal val FileType.icon: ImageVector
    get() = when (this) {
        FileType.Pdf -> FileSymbols.PictureAsPdf
        FileType.Document -> FileSymbols.Docs
        FileType.Spreadsheet -> FileSymbols.Table
        FileType.Presentation -> FileSymbols.CoPresent
        FileType.Text -> FileSymbols.Article
        FileType.Code -> FileSymbols.Code
        FileType.Image -> FileSymbols.Image
        FileType.Archive -> FileSymbols.FolderZip
        FileType.Audio -> FileSymbols.AudioFile
        FileType.Video -> FileSymbols.VideoFile
        FileType.Model -> FileSymbols.DeployedCode
        FileType.Other -> FileSymbols.Draft
    }
