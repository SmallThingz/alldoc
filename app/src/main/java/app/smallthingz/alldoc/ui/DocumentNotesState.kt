package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.DocumentNotes

internal val DocumentNotes.hasContent get() = entries.isNotEmpty() || warnings.isNotEmpty() || truncated
