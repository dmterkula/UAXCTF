package com.terkula.uaxctf.training.response

import com.fasterxml.jackson.annotation.JsonInclude
import java.sql.Timestamp

/**
 * A comment plus who it was written to. The athlete is resolved from the comment's
 * training_entity_uuid; null when the log it hangs off can't be identified.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class CoachCommentView(
    val uuid: String,
    val entityUuid: String,
    val madeBy: String,
    val message: String,
    val timestamp: Timestamp,
    val logType: String?,
    val runnerId: Int?,
    val runnerName: String?
)
