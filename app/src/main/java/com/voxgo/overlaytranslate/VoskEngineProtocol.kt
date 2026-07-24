package com.voxgo.overlaytranslate

/** Messenger message types exchanged between the main process and the isolated `:recognition` process. */
object VoskEngineProtocol {
    // client -> service
    const val MSG_INIT = 1
    const val MSG_START_MIC = 2
    const val MSG_START_CAPTURE = 3
    const val MSG_STOP = 4

    // service -> client
    const val MSG_MODEL_READY = 10
    const val MSG_MODEL_ERROR = 11
    const val MSG_PARTIAL = 12
    const val MSG_FINAL = 13

    const val KEY_TEXT = "text"
    // A file path, not raw bytes: an utterance's audio can exceed Binder's ~1MB per-transaction
    // limit, so it's written to the app's (process-shared) cache dir and only the path crosses
    // the IPC boundary - both processes belong to the same app UID and see the same filesystem.
    const val KEY_AUDIO_PATH = "audio_path"
    const val KEY_ERROR = "error"
    const val KEY_PROJECTION_RESULT_CODE = "projection_result_code"
    const val KEY_PROJECTION_DATA = "projection_data"
}
