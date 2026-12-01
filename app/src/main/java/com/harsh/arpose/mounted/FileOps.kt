package com.harsh.arpose.mounted

/** File retrieval used by list_files / upload_file. Both report through [done], possibly from another thread. */
interface FileOps {
    fun list(done: (List<Map<String, Any?>>?, String?) -> Unit)
    fun upload(file: String, url: String?, runId: String?, done: (Boolean, String?) -> Unit)
}
