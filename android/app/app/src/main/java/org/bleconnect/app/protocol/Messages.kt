package org.bleconnect.app.protocol

// Shared message type names and transport constants. Mirrors bleconnect-core.

const val RFCOMM_SERVICE_UUID = "d37b4a30-8e74-4f36-9a01-7d3a8f7c2b10"
const val MAX_CLIPBOARD_BYTES = 64 * 1024

const val CLIPBOARD = "clipboard"
const val HELLO = "hello"
const val HELLO_ACK = "hello_ack"
const val PING = "ping"
const val PONG = "pong"
const val FIND_PHONE = "find_phone"
const val FIND_PHONE_STOP = "find_phone_stop"
const val FILE_INCOMING = "file_incoming"
const val COMMANDS_SYNC = "commands_sync"
const val COMMAND_RUN = "command_run"
const val COMMAND_RESULT = "command_result"
const val BATTERY = "battery"
const val NOTIFICATION = "notification"
const val NOTIFICATION_REMOVED = "notification_removed"
const val ERROR = "error"

const val FILE_OFFER = "file_offer"
const val FILE_ACCEPT = "file_accept"
const val FILE_REJECT = "file_reject"
const val FILE_CHUNK = "file_chunk"
const val FILE_COMPLETE = "file_complete"
const val FILE_RESULT = "file_result"
const val FILE_CANCEL = "file_cancel"

/** Message types carried over BLE control frames. */
val CONTROL_TYPES: Set<String> = setOf(
    HELLO,
    HELLO_ACK,
    PING,
    PONG,
    FIND_PHONE,
    FIND_PHONE_STOP,
    FILE_INCOMING,
    COMMANDS_SYNC,
    COMMAND_RUN,
    COMMAND_RESULT,
    BATTERY,
    NOTIFICATION,
    NOTIFICATION_REMOVED,
    ERROR,
)

/** Message types carried over the RFCOMM link. */
val FILE_TYPES: Set<String> = setOf(
    FILE_OFFER,
    FILE_ACCEPT,
    FILE_REJECT,
    FILE_CHUNK,
    FILE_COMPLETE,
    FILE_RESULT,
    FILE_CANCEL,
)

fun isControl(type: String): Boolean = type in CONTROL_TYPES

fun isFile(type: String): Boolean = type in FILE_TYPES
