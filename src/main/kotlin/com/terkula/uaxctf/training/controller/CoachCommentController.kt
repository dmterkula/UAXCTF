package com.terkula.uaxctf.training.controller

import com.terkula.uaxctf.training.request.comments.DeleteCommentRequest
import com.terkula.uaxctf.training.request.comments.EditCommentRequest
import com.terkula.uaxctf.training.response.CoachCommentView
import com.terkula.uaxctf.training.service.CoachCommentService
import org.springframework.web.bind.annotation.*

@RestController
class CoachCommentController(val coachCommentService: CoachCommentService) {

    @RequestMapping(value = ["training-comment/by-author"], method = [RequestMethod.GET])
    fun recentByAuthor(
        @RequestParam madeBy: String,
        @RequestParam(defaultValue = "7") days: Int
    ): List<CoachCommentView> = coachCommentService.recentByAuthor(madeBy, days.coerceIn(1, 60))

    @RequestMapping(value = ["training-comment/edit"], method = [RequestMethod.POST])
    fun edit(@RequestBody request: EditCommentRequest): CoachCommentView =
        coachCommentService.edit(request.uuid, request.madeBy, request.message)

    @RequestMapping(value = ["training-comment/delete"], method = [RequestMethod.POST])
    fun delete(@RequestBody request: DeleteCommentRequest): CoachCommentView =
        coachCommentService.delete(request.uuid, request.madeBy)
}
