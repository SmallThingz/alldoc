package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import app.smallthingz.alldoc.ui.PrintTextLayer

/** A caller-owned bitmap and any printable text verified against that same bitmap. */
class PrintPage internal constructor(val bitmap: Bitmap, internal val text: PrintTextLayer?)
