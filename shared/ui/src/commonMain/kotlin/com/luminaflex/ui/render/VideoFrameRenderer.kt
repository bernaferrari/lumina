package com.luminaflex.ui.render

import androidx.compose.ui.graphics.ImageBitmap
import com.luminaflex.engine.protocol.VideoFrame

expect fun VideoFrame.toImageBitmap(): ImageBitmap?