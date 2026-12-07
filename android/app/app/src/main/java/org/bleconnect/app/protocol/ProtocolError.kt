package org.bleconnect.app.protocol

/**
 * Raised when a packet or frame is malformed or unsupported.
 *
 * Mirrors Python's `protocol.ProtocolError`, which subclasses `ValueError`;
 * `IllegalArgumentException` is the Kotlin equivalent.
 */
class ProtocolError(message: String) : IllegalArgumentException(message)
