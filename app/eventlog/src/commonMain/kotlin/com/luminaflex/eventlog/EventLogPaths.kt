package com.luminaflex.eventlog

/** Absolute path to the append-only JSONL interaction log on this platform. */
expect fun resolveInteractionLogPath(): String
