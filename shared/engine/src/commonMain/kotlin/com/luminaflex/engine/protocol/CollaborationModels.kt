package com.luminaflex.engine.protocol

data class CollaboratorCursor(
    val participantId: String,
    val name: String,
    val x: Float,
    val y: Float,
    val active: Boolean,
)

data class CollaboratorParticipant(
    val participantId: String,
    val name: String,
    val joined: Boolean,
)