package com.terkula.uaxctf.training.service

import com.terkula.uaxctf.statistics.repository.RunnerRepository
import com.terkula.uaxctf.training.model.TrainingComment
import com.terkula.uaxctf.training.repository.CrossTrainingRecordRepository
import com.terkula.uaxctf.training.repository.LiftingRecordRepository
import com.terkula.uaxctf.training.repository.RunnersTrainingRunRepository
import com.terkula.uaxctf.training.repository.TrainingCommentReactionRepository
import com.terkula.uaxctf.training.repository.TrainingCommentRepository
import com.terkula.uaxctf.training.repository.XcPreMeetLogRepository
import com.terkula.uaxctf.training.response.CoachCommentView
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Lets a coach find, fix, or take back their own comments. Every write checks that the
 * caller is the comment's author.
 */
@Service
class CoachCommentService(
    val trainingCommentRepository: TrainingCommentRepository,
    val trainingCommentReactionRepository: TrainingCommentReactionRepository,
    val runnersTrainingRunRepository: RunnersTrainingRunRepository,
    val crossTrainingRecordRepository: CrossTrainingRecordRepository,
    val liftingRecordRepository: LiftingRecordRepository,
    val preMeetLogRepository: XcPreMeetLogRepository,
    val runnerRepository: RunnerRepository
) {

    fun recentByAuthor(madeBy: String, days: Int): List<CoachCommentView> {
        // Stored timestamps can be skewed by a few hours (clients send UTC, Jackson reads it as
        // Eastern), so pad the window by a day rather than cut off something just written.
        val since = Timestamp.from(Instant.now().minus((days + 1).toLong(), ChronoUnit.DAYS))
        return trainingCommentRepository.findByMadeByAndTimestampAfterOrderByTimestampDesc(madeBy, since)
            .map { toView(it) }
    }

    fun edit(uuid: String, madeBy: String, message: String): CoachCommentView {
        val text = message.trim()
        if (text.isEmpty()) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Message can't be empty")
        val comment = ownedComment(uuid, madeBy)
        comment.message = text
        return toView(trainingCommentRepository.save(comment))
    }

    fun delete(uuid: String, madeBy: String): CoachCommentView {
        val comment = ownedComment(uuid, madeBy)
        val view = toView(comment)
        trainingCommentReactionRepository.deleteByCommentUuid(uuid)
        trainingCommentRepository.deleteByUuid(uuid)
        return view
    }

    private fun ownedComment(uuid: String, madeBy: String): TrainingComment {
        val comment = trainingCommentRepository.findByUuid(uuid)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "No comment $uuid")
        if (comment.madeBy != madeBy) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "That comment was written by someone else")
        }
        return comment
    }

    private fun toView(comment: TrainingComment): CoachCommentView {
        val (logType, runnerId) = resolveLog(comment.trainingEntityUuid)
        val runnerName = runnerId?.let { runnerRepository.findById(it).orElse(null)?.name }
        return CoachCommentView(
            uuid = comment.uuid,
            entityUuid = comment.trainingEntityUuid,
            madeBy = comment.madeBy,
            message = comment.message,
            timestamp = comment.timestamp,
            logType = logType,
            runnerId = runnerId,
            runnerName = runnerName
        )
    }

    /**
     * Works out which log (and athlete) an entity key belongs to, using the reply queue's key
     * conventions: record uuids for runs, cross training, lifting and pre-meet logs;
     * workoutUuid + runnerId for workouts; meetId-runnerId for post-meet logs.
     */
    private fun resolveLog(entityUuid: String): Pair<String?, Int?> {
        runnersTrainingRunRepository.findByUuid(entityUuid).firstOrNull()?.let { return "TRAINING_RUN" to it.runnerId }
        crossTrainingRecordRepository.findByUuid(entityUuid).firstOrNull()?.let { return "CROSS_TRAINING" to it.runnerId }
        liftingRecordRepository.findByUuid(entityUuid)?.let { return "LIFTING" to it.runnerId }
        preMeetLogRepository.findByUuid(entityUuid).firstOrNull()?.let { return "PRE_MEET" to it.runnerId }

        if (entityUuid.length > UUID_LENGTH && entityUuid[UUID_LENGTH].isDigit()) {
            entityUuid.substring(UUID_LENGTH).toIntOrNull()?.let { return "WORKOUT" to it }
        }
        entityUuid.substringAfterLast('-', "").toIntOrNull()?.let { return "POST_MEET" to it }
        return null to null
    }

    companion object {
        private const val UUID_LENGTH = 36
    }
}
