package com.terkula.uaxctf.training.request.comments

/** Edit a comment's text. [madeBy] must match the comment's author, so one coach can't rewrite another's words. */
data class EditCommentRequest(
    val uuid: String,
    val madeBy: String,
    val message: String
)

/** Delete a comment (and its reactions). [madeBy] must match the comment's author. */
data class DeleteCommentRequest(
    val uuid: String,
    val madeBy: String
)
