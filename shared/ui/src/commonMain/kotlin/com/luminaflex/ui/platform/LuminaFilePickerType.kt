package com.luminaflex.ui.platform

import io.github.vinceglb.filekit.dialogs.FileKitType

/** Gallery-oriented on phones; full file picker on desktop. */
internal expect fun luminaFilePickerType(): FileKitType
