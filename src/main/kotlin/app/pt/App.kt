package app.pt

import java.time.LocalDate
import app.pt.api.ApiException
import app.pt.api.ErrorBody
import app.pt.api.ErrorDetail
import app.pt.api.badRequest
import app.pt.api.unauthorized
import app.pt.auth.Principal
import app.pt.auth.TokenVerifier
import app.pt.credits.AdjustPackageRequest
import app.pt.credits.PackagePaymentRequest
import app.pt.credits.CreatePackageRequest
import app.pt.credits.CreditService
import app.pt.credits.TransferPackageRequest
import app.pt.credits.UpdatePolicyRequest
import app.pt.measurements.CreateMeasurementRequest
import app.pt.measurements.MeasurementService
import app.pt.gyms.AddTrainerRequest
import app.pt.gyms.CancelClassRequest
import app.pt.gyms.ClassAttendanceRequest
import app.pt.gyms.ClassService
import app.pt.gyms.AddClassParticipantRequest
import app.pt.gyms.UpdateClassRequest
import app.pt.gyms.CreateClassRequest
import app.pt.gyms.CreateGymRequest
import app.pt.gyms.GymInfoRequest
import app.pt.gyms.GymManagerService
import app.pt.gyms.GymReportService
import app.pt.gyms.GymScheduleService
import app.pt.gyms.GymService
import app.pt.gyms.InviteTrainerRequest
import app.pt.gyms.JoinGymRequest
import app.pt.gyms.LeaveGymRequest
import app.pt.gyms.ManagerAccessRequest
import app.pt.gyms.PackagesByRequest
import app.pt.gyms.TeachingRequest
import app.pt.health.ReviewParqRequest
import app.pt.health.ParqService
import app.pt.health.SubmitParqRequest
import app.pt.notifications.NotificationService
import app.pt.notifications.PushTokenRequest
import app.pt.notifications.ReadNotificationsRequest
import app.pt.notifications.UpdateNotificationSettingsRequest
import app.pt.nutrition.ApproveTargetRequest
import app.pt.nutrition.CopyDayRequest
import app.pt.nutrition.FoodInput
import app.pt.nutrition.FoodLogRequest
import app.pt.nutrition.FoodService
import app.pt.nutrition.NutritionService
import app.pt.nutrition.NutritionSetupRequest
import app.pt.nutrition.NutritionSharingRequest
import app.pt.nutrition.NutritionWeightRequest
import app.pt.nutrition.TargetRequest
import app.pt.programs.AttachWorkoutRequest
import app.pt.programs.CreateExerciseRequest
import app.pt.programs.CreateTagRequest
import app.pt.programs.ExerciseTagsRequest
import app.pt.programs.LogSetRequest
import app.pt.programs.MoveExerciseRequest
import app.pt.programs.ProgramExerciseInput
import app.pt.programs.WorkoutExerciseUpdate
import app.pt.programs.ProgramInput
import app.pt.programs.ProgramService
import app.pt.programs.ProgressService
import app.pt.programs.WorkoutService
import app.pt.relationships.AcceptInviteRequest
import app.pt.relationships.AssignProgramRequest
import app.pt.relationships.CalendarSharingRequest
import app.pt.relationships.MeasurementEvaluationRequest
import app.pt.relationships.PersonalSharingRequest
import app.pt.programs.PersonalWorkoutDone
import app.pt.programs.PersonalWorkoutMove
import app.pt.programs.PersonalWorkoutRequest
import app.pt.programs.PersonalWorkoutService
import app.pt.relationships.ProgramSharingRequest
import app.pt.relationships.SetPermissionRequest
import app.pt.relationships.CreateRelationshipRequest
import app.pt.relationships.InviteService
import app.pt.relationships.RelationshipGymRequest
import app.pt.relationships.RelationshipService
import app.pt.relationships.RespondRequest
import app.pt.relationships.TrainerNoteRequest
import app.pt.relationships.TrainerNoteService
import app.pt.sessions.AddParticipantRequest
import app.pt.sessions.AttendanceRequest
import app.pt.sessions.AvailabilityService
import app.pt.sessions.UpdateAvailabilityRequest
import app.pt.sessions.CancelSessionRequest
import app.pt.sessions.CreateSessionRequest
import app.pt.sessions.SessionRespondRequest
import app.pt.sessions.RescheduleRequest
import app.pt.sessions.RescheduleRespondRequest
import app.pt.sessions.SessionService
import app.pt.users.UpdateMeRequest
import app.pt.users.User
import app.pt.users.AccountService
import app.pt.users.FeedbackRequest
import app.pt.users.PrivacyConsentRequest
import app.pt.users.UserService
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.javalin.Javalin
import io.javalin.config.RoutesConfig
import io.javalin.http.Context
import io.javalin.json.JavalinJackson
import org.jooq.DSLContext
import org.slf4j.LoggerFactory
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID

private val log = LoggerFactory.getLogger("app.pt.App")

fun objectMapper(): ObjectMapper = jacksonObjectMapper()
    .registerModule(JavaTimeModule())
    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    .disable(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
    .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

private const val USER_ATTR = "currentUser"
private const val PRINCIPAL_ATTR = "principal"

/** HTTP katmanı: kimlik doğrulama, rotalar ve hata yönetimi. İş mantığı servislerdedir. */
class ApiServer(
    private val verifier: TokenVerifier,
    private val dsl: DSLContext,
    private val users: UserService,
    private val relationships: RelationshipService,
    private val invites: InviteService,
    private val sessions: SessionService,
    private val programs: ProgramService,
    private val workouts: WorkoutService,
    private val credits: CreditService,
    private val measurements: MeasurementService,
    private val parq: ParqService,
    private val progress: ProgressService,
    private val availability: AvailabilityService,
    private val accounts: AccountService,
    private val notifications: NotificationService,
    private val gyms: GymService,
    private val classes: ClassService,
    private val gymSchedule: GymScheduleService,
    private val gymReports: GymReportService,
    private val gymManagers: GymManagerService,
    private val trainerNotes: TrainerNoteService,
    private val foods: FoodService,
    private val nutrition: NutritionService,
    private val personal: PersonalWorkoutService,
    private val publicPages: app.pt.web.PublicPages = app.pt.web.PublicPages(app.pt.web.PublicInfo()),
    private val versionGate: app.pt.web.AppVersionGate = app.pt.web.AppVersionGate(null),
) {
    fun create(): Javalin {
        return Javalin.create { cfg ->
            cfg.jsonMapper(JavalinJackson(objectMapper(), true))
            cfg.startup.showJavalinBanner = false
            cfg.startup.showOldJavalinVersionWarning = false
            routes(cfg.routes)
        }
    }

    private fun routes(app: RoutesConfig) {
        app.before("/api/*") { ctx ->
            versionGate.check(ctx.header("X-App-Version"))
            val header = ctx.header("Authorization") ?: throw unauthorized()
            if (!header.startsWith("Bearer ")) throw unauthorized()
            val principal = verifier.verify(header.removePrefix("Bearer ").trim())
            ctx.attribute(PRINCIPAL_ATTR, principal)
            ctx.attribute(USER_ATTR, users.ensure(principal))
        }

        publicPages.register(app)
        // Davet linkini oturumsuz açan kişi hocanın adını görsün; `/api` dışında olduğu için oturum istemez.
        app.get("/public/invites/{code}") { ctx -> ctx.json(invites.preview(ctx.pathParam("code"))) }

        app.get("/health") { ctx ->
            dsl.selectOne().fetch()
            ctx.json(mapOf("status" to "ok"))
        }

        app.get("/api/me") { ctx -> ctx.json(ctx.user()) }
        app.patch("/api/me") { ctx -> ctx.json(users.updateMe(ctx.user(), ctx.body<UpdateMeRequest>())) }
        app.get("/api/me/notifications") { ctx -> ctx.json(notifications.list(ctx.user(), ctx.queryParam("profile"))) }
        app.get("/api/me/notifications/unread") { ctx -> ctx.json(notifications.unread(ctx.user(), ctx.queryParam("profile"))) }
        app.post("/api/me/notifications/read") { ctx ->
            notifications.markRead(ctx.user(), ctx.body<ReadNotificationsRequest>())
            ctx.status(204)
        }
        app.get("/api/me/notification-settings") { ctx -> ctx.json(notifications.settings(ctx.user().id)) }
        app.put("/api/me/notification-settings") { ctx ->
            ctx.json(notifications.updateSettings(ctx.user(), ctx.body<UpdateNotificationSettingsRequest>()))
        }
        app.put("/api/me/push-token") { ctx ->
            notifications.registerToken(ctx.user(), ctx.body<PushTokenRequest>())
            ctx.status(204)
        }
        app.delete("/api/me/push-token") { ctx ->
            notifications.removeToken(ctx.user(), ctx.body<PushTokenRequest>())
            ctx.status(204)
        }
        app.post("/api/me/privacy-consent") { ctx -> ctx.json(users.acceptPrivacy(ctx.user(), ctx.body<PrivacyConsentRequest>())) }
        app.post("/api/feedback") { ctx ->
            users.submitFeedback(ctx.user(), ctx.body<FeedbackRequest>())
            ctx.status(201)
        }
        app.delete("/api/me") { ctx ->
            accounts.delete(ctx.user())
            val uid = ctx.attribute<Principal>(PRINCIPAL_ATTR)?.uid
            if (uid != null) {
                try {
                    verifier.deleteAccount(uid)
                } catch (e: Exception) {
                    // Veritabanındaki kayıt anonimleştirildi; kimlik hesabı silinemese de aynı kişi girerse boş bir hesapla başlar.
                    log.error("Kimlik sağlayıcıdaki hesap silinemedi", e)
                }
            }
            ctx.status(204)
        }

        app.get("/api/me/summary") { ctx ->
            ctx.json(credits.trainerSummary(ctx.user(), ctx.timeQuery("from"), ctx.timeQuery("to")))
        }
        app.get("/api/me/availability") { ctx ->
            ctx.json(availability.mine(ctx.user(), ctx.queryParam("week")?.let { parseDate(it) }))
        }
        app.delete("/api/me/availability/weeks/{week}") { ctx ->
            ctx.json(availability.resetWeek(ctx.user(), parseDate(ctx.pathParam("week"))))
        }
        app.put("/api/me/availability") { ctx ->
            ctx.json(availability.replace(ctx.user(), ctx.body<UpdateAvailabilityRequest>()))
        }
        app.get("/api/relationships/{id}/availability") { ctx ->
            ctx.json(availability.forRelationship(ctx.user(), ctx.uuidParam("id")))
        }
        app.get("/api/me/policy") { ctx -> ctx.json(credits.policy(ctx.user().id)) }
        app.put("/api/me/policy") { ctx -> ctx.json(credits.updatePolicy(ctx.user(), ctx.body<UpdatePolicyRequest>())) }

        app.get("/api/relationships/{id}/credits") { ctx -> ctx.json(credits.summary(ctx.user(), ctx.uuidParam("id"))) }
        app.post("/api/relationships/{id}/packages") { ctx ->
            ctx.status(201).json(credits.createPackage(ctx.user(), ctx.uuidParam("id"), ctx.body<CreatePackageRequest>()))
        }
        app.get("/api/packages/{id}/history") { ctx ->
            ctx.json(credits.packageHistory(ctx.user(), ctx.uuidParam("id")))
        }
        app.put("/api/packages/{id}/payment") { ctx ->
            ctx.jsonOrEmpty(credits.setPayment(ctx.user(), ctx.uuidParam("id"), ctx.body<PackagePaymentRequest>()))
        }
        app.post("/api/packages/{id}/adjust") { ctx ->
            ctx.jsonOrEmpty(credits.adjust(ctx.user(), ctx.uuidParam("id"), ctx.body<AdjustPackageRequest>()))
        }
        app.post("/api/packages/{id}/close") { ctx ->
            val body = if (ctx.body().isBlank()) null else ctx.body<AdjustPackageRequest>()
            ctx.jsonOrEmpty(credits.close(ctx.user(), ctx.uuidParam("id"), body))
        }
        app.post("/api/packages/{id}/transfer") { ctx ->
            credits.transfer(ctx.user(), ctx.uuidParam("id"), ctx.body<TransferPackageRequest>())
            ctx.status(204)
        }

        app.get("/api/relationships") { ctx -> ctx.json(relationships.list(ctx.user())) }
        app.post("/api/relationships") { ctx ->
            ctx.status(202).json(relationships.request(ctx.user(), ctx.body<CreateRelationshipRequest>()))
        }
        app.post("/api/relationships/{id}/respond") { ctx ->
            ctx.json(relationships.respond(ctx.user(), ctx.uuidParam("id"), ctx.body<RespondRequest>()))
        }
        app.get("/api/relationships/{id}/profile") { ctx ->
            ctx.json(relationships.counterpartProfile(ctx.user(), ctx.uuidParam("id")))
        }
        app.get("/api/relationships/{id}/note") { ctx -> ctx.json(trainerNotes.get(ctx.user(), ctx.uuidParam("id"))) }
        app.put("/api/relationships/{id}/note") { ctx ->
            ctx.json(trainerNotes.save(ctx.user(), ctx.uuidParam("id"), ctx.bodyAsClass(TrainerNoteRequest::class.java)))
        }
        app.get("/api/relationships/{id}/metrics") { ctx ->
            ctx.json(sessions.metrics(ctx.user(), ctx.uuidParam("id")))
        }
        app.get("/api/relationships/{id}/visits") { ctx ->
            ctx.json(gymSchedule.relationshipVisits(ctx.user(), ctx.uuidParam("id")))
        }
        app.get("/api/relationships/{id}/history") { ctx ->
            ctx.json(sessions.history(ctx.user(), ctx.uuidParam("id")))
        }
        app.get("/api/relationships/{id}/progress/history") { ctx ->
            val raw = ctx.queryParam("weeks")
            val weeks = if (raw == "all") null else raw?.let {
                it.toIntOrNull() ?: throw badRequest("invalid_weeks", "Hafta sayısı geçerli değil")
            }
            ctx.json(progress.history(ctx.user(), ctx.uuidParam("id"), weeks, all = raw == "all"))
        }
        app.get("/api/relationships/{id}/progress") { ctx ->
            val window = ctx.queryParam("window")?.let {
                it.toIntOrNull() ?: throw badRequest("invalid_window", "Antrenman sayısı geçerli değil")
            }
            ctx.json(progress.progress(ctx.user(), ctx.uuidParam("id"), window))
        }
        app.get("/api/relationships/{id}/measurements") { ctx ->
            ctx.json(measurements.list(ctx.user(), ctx.uuidParam("id")))
        }
        app.post("/api/relationships/{id}/measurements") { ctx ->
            ctx.status(201).json(measurements.create(ctx.user(), ctx.uuidParam("id"), ctx.body<CreateMeasurementRequest>()))
        }
        app.get("/api/relationships/{id}/parq") { ctx ->
            ctx.json(parq.get(ctx.user(), ctx.uuidParam("id")))
        }
        app.post("/api/relationships/{id}/parq/review") { ctx ->
            ctx.json(parq.review(ctx.user(), ctx.uuidParam("id"), ctx.body<ReviewParqRequest>()))
        }
        app.post("/api/relationships/{id}/parq") { ctx ->
            ctx.status(201).json(parq.submit(ctx.user(), ctx.uuidParam("id"), ctx.body<SubmitParqRequest>()))
        }
        app.delete("/api/measurements/{id}") { ctx ->
            measurements.delete(ctx.user(), ctx.uuidParam("id"))
            ctx.status(204)
        }
        app.put("/api/relationships/{id}/program") { ctx ->
            ctx.json(relationships.assignProgram(ctx.user(), ctx.uuidParam("id"), ctx.body<AssignProgramRequest>()))
        }
        app.get("/api/relationships/{id}/program") { ctx ->
            ctx.json(programs.load(relationships.sharedProgramId(ctx.user(), ctx.uuidParam("id"))))
        }
        app.get("/api/relationships/{id}/programs") { ctx ->
            ctx.json(relationships.programHistory(ctx.user(), ctx.uuidParam("id")))
        }
        app.get("/api/relationships/{id}/programs/{assignmentId}") { ctx ->
            ctx.json(relationships.assignedProgramContent(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("assignmentId")))
        }
        app.put("/api/relationships/{id}/set-permission") { ctx ->
            ctx.json(relationships.setSetPermission(ctx.user(), ctx.uuidParam("id"), ctx.body<SetPermissionRequest>()))
        }
        app.put("/api/relationships/{id}/program-sharing") { ctx ->
            ctx.json(relationships.setProgramSharing(ctx.user(), ctx.uuidParam("id"), ctx.body<ProgramSharingRequest>()))
        }
        app.put("/api/relationships/{id}/calendar-sharing") { ctx ->
            ctx.json(relationships.setCalendarSharing(ctx.user(), ctx.uuidParam("id"), ctx.body<CalendarSharingRequest>()))
        }
        app.put("/api/relationships/{id}/measurement-evaluation") { ctx ->
            ctx.json(relationships.setMeasurementEvaluation(ctx.user(), ctx.uuidParam("id"), ctx.body<MeasurementEvaluationRequest>()))
        }
        app.put("/api/relationships/{id}/gym") { ctx ->
            ctx.json(relationships.setGym(ctx.user(), ctx.uuidParam("id"), ctx.body<RelationshipGymRequest>()))
        }
        app.get("/api/relationships/{id}/busy") { ctx ->
            ctx.json(
                sessions.trainerBusy(
                    ctx.user(), ctx.uuidParam("id"), ctx.timeQuery("from"), ctx.timeQuery("to"),
                    ctx.queryParam("ignore")?.let {
                        try { UUID.fromString(it) } catch (_: IllegalArgumentException) { throw badRequest("invalid_id", "Geçersiz kimlik") }
                    },
                ),
            )
        }
        app.post("/api/relationships/{id}/end") { ctx ->
            ctx.json(relationships.end(ctx.user(), ctx.uuidParam("id")))
        }

        app.post("/api/invites") { ctx -> ctx.status(201).json(invites.create(ctx.user())) }
        app.post("/api/invites/accept") { ctx ->
            ctx.json(invites.accept(ctx.user(), ctx.body<AcceptInviteRequest>()))
        }

        app.get("/api/gyms") { ctx -> ctx.json(gyms.list(ctx.user())) }
        app.post("/api/gyms") { ctx -> ctx.status(201).json(gyms.create(ctx.user(), ctx.body<CreateGymRequest>())) }
        app.get("/api/gyms/closed") { ctx -> ctx.json(gymManagers.closed(ctx.user())) }
        app.post("/api/gyms/join") { ctx -> ctx.json(gyms.join(ctx.user(), ctx.body<JoinGymRequest>())) }
        app.put("/api/gyms/teaching") { ctx -> ctx.json(gyms.setTeaching(ctx.user(), ctx.body<TeachingRequest>())) }
        app.get("/api/gym-schedule") { ctx ->
            ctx.json(gymSchedule.schedule(ctx.user(), ctx.timeQuery("from"), ctx.timeQuery("to")))
        }
        app.get("/api/gym-reports/months") { ctx -> ctx.json(gymReports.months(ctx.user(), ctx.gymQuery())) }
        app.get("/api/gym-reports") { ctx -> ctx.json(gymReports.report(ctx.user(), ctx.gymQuery(), ctx.queryParam("month"))) }
        app.get("/api/gyms/{id}/stats") { ctx ->
            ctx.json(gymSchedule.stats(ctx.user(), ctx.uuidParam("id"), ctx.queryParam("month")))
        }
        app.get("/api/gyms/{id}/students") { ctx -> ctx.json(gymSchedule.students(ctx.user(), ctx.uuidParam("id"))) }
        app.get("/api/gyms/{id}/students/{userId}") { ctx ->
            ctx.json(gymSchedule.student(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("userId")))
        }
        app.get("/api/gyms/{id}") { ctx -> ctx.json(gyms.detail(ctx.user(), ctx.uuidParam("id"))) }
        app.put("/api/gyms/{id}") { ctx -> ctx.json(gyms.update(ctx.user(), ctx.uuidParam("id"), ctx.body<GymInfoRequest>())) }
        app.post("/api/gyms/{id}/leave") { ctx ->
            gyms.leave(ctx.user(), ctx.uuidParam("id"), ctx.body<LeaveGymRequest>())
            ctx.status(204)
        }
        app.put("/api/gyms/{id}/packages-by") { ctx ->
            gyms.setPackagesBy(ctx.user(), ctx.uuidParam("id"), ctx.body<PackagesByRequest>())
            ctx.status(204)
        }
        app.put("/api/gyms/{id}/trainers/{userId}/packages-by") { ctx ->
            gyms.setTrainerPackagesBy(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("userId"), ctx.body<PackagesByRequest>())
            ctx.status(204)
        }
        app.post("/api/gyms/{id}/relationships/{relationshipId}/packages") { ctx ->
            credits.createGymPackage(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("relationshipId"), ctx.body<CreatePackageRequest>())
            ctx.status(204)
        }
        app.post("/api/gyms/{id}/trainer-invites") { ctx ->
            ctx.status(201).json(gyms.inviteTrainer(ctx.user(), ctx.uuidParam("id"), ctx.body<InviteTrainerRequest>()))
        }
        app.post("/api/gyms/{id}/trainers") { ctx ->
            gyms.addTrainer(ctx.user(), ctx.uuidParam("id"), ctx.body<AddTrainerRequest>())
            ctx.status(204)
        }
        app.post("/api/gyms/{id}/student-code") { ctx ->
            ctx.status(201).json(gyms.renewStudentCode(ctx.user(), ctx.uuidParam("id")))
        }
        app.get("/api/gyms/{id}/managers") { ctx -> ctx.json(gymManagers.list(ctx.user(), ctx.uuidParam("id"))) }
        app.post("/api/gyms/{id}/manager-invites") { ctx ->
            ctx.status(201).json(gymManagers.invite(ctx.user(), ctx.uuidParam("id"), ctx.body<ManagerAccessRequest>()))
        }
        app.put("/api/gyms/{id}/managers/{userId}") { ctx ->
            gymManagers.update(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("userId"), ctx.body<ManagerAccessRequest>())
            ctx.status(204)
        }
        app.delete("/api/gyms/{id}/managers/{userId}") { ctx ->
            gymManagers.remove(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("userId"))
            ctx.status(204)
        }
        app.post("/api/gyms/{id}/close") { ctx ->
            gymManagers.close(ctx.user(), ctx.uuidParam("id"))
            ctx.status(204)
        }
        app.post("/api/gyms/{id}/reopen") { ctx -> ctx.json(gymManagers.reopen(ctx.user(), ctx.uuidParam("id"))) }
        app.delete("/api/gyms/{id}/members/{userId}") { ctx ->
            gyms.removeMember(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("userId"), ctx.queryParam("role"))
            ctx.status(204)
        }
        app.post("/api/gyms/{id}/classes") { ctx ->
            ctx.status(201).json(classes.create(ctx.user(), ctx.uuidParam("id"), ctx.body<CreateClassRequest>()))
        }
        app.get("/api/classes") { ctx ->
            ctx.json(classes.list(ctx.user(), ctx.timeQuery("from"), ctx.timeQuery("to")))
        }
        app.get("/api/classes/{id}") { ctx -> ctx.json(classes.get(ctx.user(), ctx.uuidParam("id"))) }
        app.put("/api/classes/{id}") { ctx ->
            ctx.json(classes.update(ctx.user(), ctx.uuidParam("id"), ctx.body<UpdateClassRequest>()))
        }
        app.get("/api/classes/{id}/candidates") { ctx -> ctx.json(classes.candidates(ctx.user(), ctx.uuidParam("id"))) }
        app.post("/api/classes/{id}/participants") { ctx ->
            ctx.json(classes.addParticipant(ctx.user(), ctx.uuidParam("id"), ctx.body<AddClassParticipantRequest>()))
        }
        app.delete("/api/classes/{id}/participants/{userId}") { ctx ->
            ctx.json(classes.removeParticipant(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("userId")))
        }
        app.post("/api/classes/{id}/join") { ctx -> ctx.json(classes.join(ctx.user(), ctx.uuidParam("id"))) }
        app.post("/api/classes/{id}/leave") { ctx -> ctx.json(classes.leave(ctx.user(), ctx.uuidParam("id"))) }
        app.post("/api/classes/{id}/cancel") { ctx ->
            ctx.json(classes.cancel(ctx.user(), ctx.uuidParam("id"), ctx.body<CancelClassRequest>()))
        }
        app.post("/api/classes/{id}/attendance") { ctx ->
            ctx.json(classes.attendance(ctx.user(), ctx.uuidParam("id"), ctx.body<ClassAttendanceRequest>()))
        }

        app.get("/api/sessions/unanswered") { ctx ->
            ctx.json(sessions.unanswered(ctx.user()))
        }
        app.post("/api/sessions/{id}/dismiss-unanswered") { ctx ->
            ctx.json(sessions.dismissUnanswered(ctx.user(), ctx.uuidParam("id")))
        }
        app.post("/api/relationships/{id}/uncovered/{sessionId}/charge") { ctx ->
            ctx.json(credits.chargeUncovered(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("sessionId")))
        }
        app.post("/api/relationships/{id}/uncovered/{sessionId}/dismiss") { ctx ->
            ctx.json(credits.dismissUncovered(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("sessionId")))
        }
        app.get("/api/sessions") { ctx ->
            ctx.json(sessions.list(ctx.user(), ctx.timeQuery("from"), ctx.timeQuery("to")))
        }
        app.post("/api/sessions") { ctx ->
            ctx.status(201).json(sessions.create(ctx.user(), ctx.body<CreateSessionRequest>()))
        }
        app.get("/api/sessions/{id}") { ctx ->
            ctx.json(sessions.get(ctx.user(), ctx.uuidParam("id")))
        }
        app.post("/api/sessions/{id}/respond") { ctx ->
            ctx.json(sessions.respond(ctx.user(), ctx.uuidParam("id"), ctx.body<SessionRespondRequest>()))
        }
        app.post("/api/sessions/{id}/participants") { ctx ->
            ctx.json(sessions.addParticipant(ctx.user(), ctx.uuidParam("id"), ctx.body<AddParticipantRequest>()))
        }
        app.delete("/api/sessions/{id}/participants/{studentId}") { ctx ->
            ctx.json(sessions.removeParticipant(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("studentId")))
        }
        app.post("/api/sessions/{id}/reschedule") { ctx ->
            ctx.json(sessions.reschedule(ctx.user(), ctx.uuidParam("id"), ctx.body<RescheduleRequest>()))
        }
        app.post("/api/sessions/{id}/reschedule/respond") { ctx ->
            ctx.json(sessions.respondReschedule(ctx.user(), ctx.uuidParam("id"), ctx.body<RescheduleRespondRequest>()))
        }
        app.delete("/api/sessions/{id}/reschedule") { ctx ->
            ctx.json(sessions.withdrawReschedule(ctx.user(), ctx.uuidParam("id")))
        }
        app.post("/api/sessions/{id}/cancel") { ctx ->
            ctx.json(sessions.cancel(ctx.user(), ctx.uuidParam("id"), ctx.body<CancelSessionRequest>()))
        }

        app.post("/api/sessions/{id}/attendance") { ctx ->
            ctx.json(sessions.attendance(ctx.user(), ctx.uuidParam("id"), ctx.body<AttendanceRequest>()))
        }

        app.get("/api/exercises") { ctx -> ctx.json(programs.listExercises(ctx.user())) }
        app.put("/api/exercises/{id}/tags") { ctx ->
            ctx.json(programs.setExerciseTags(ctx.user(), ctx.uuidParam("id"), ctx.body<ExerciseTagsRequest>()))
        }
        app.get("/api/tags") { ctx -> ctx.json(programs.listTags(ctx.user())) }
        app.post("/api/tags") { ctx -> ctx.status(201).json(programs.createTag(ctx.user(), ctx.body<CreateTagRequest>())) }
        app.delete("/api/tags/{id}") { ctx ->
            programs.deleteTag(ctx.user(), ctx.uuidParam("id"))
            ctx.status(204)
        }
        app.post("/api/exercises") { ctx ->
            ctx.status(201).json(programs.createExercise(ctx.user(), ctx.body<CreateExerciseRequest>()))
        }

        app.get("/api/programs") { ctx -> ctx.json(programs.list(ctx.user())) }
        app.post("/api/programs") { ctx -> ctx.status(201).json(programs.create(ctx.user(), ctx.body<ProgramInput>())) }
        app.get("/api/programs/{id}") { ctx -> ctx.json(programs.get(ctx.user(), ctx.uuidParam("id"))) }
        app.put("/api/programs/{id}") { ctx ->
            ctx.json(programs.update(ctx.user(), ctx.uuidParam("id"), ctx.body<ProgramInput>()))
        }
        app.get("/api/programs/{id}/upcoming") { ctx -> ctx.json(workouts.upcomingFromProgram(ctx.user(), ctx.uuidParam("id"))) }
        app.post("/api/programs/{id}/refresh-upcoming") { ctx -> ctx.json(workouts.refreshFromProgram(ctx.user(), ctx.uuidParam("id"))) }
        app.delete("/api/programs/{id}") { ctx ->
            programs.archive(ctx.user(), ctx.uuidParam("id"))
            ctx.status(204)
        }

        app.get("/api/sessions/{id}/workout") { ctx -> ctx.json(workouts.get(ctx.user(), ctx.uuidParam("id"), ctx.studentParam())) }
        app.put("/api/sessions/{id}/workout") { ctx ->
            ctx.json(workouts.attach(ctx.user(), ctx.uuidParam("id"), ctx.body<AttachWorkoutRequest>(), ctx.studentParam()))
        }
        app.delete("/api/sessions/{id}/workout") { ctx -> ctx.json(workouts.detach(ctx.user(), ctx.uuidParam("id"), ctx.studentParam())) }
        app.post("/api/sessions/{id}/workout/review") { ctx -> ctx.json(workouts.review(ctx.user(), ctx.uuidParam("id"), ctx.studentParam())) }
        app.put("/api/sessions/{id}/workout/exercises/{exerciseId}/sets/{setIndex}") { ctx ->
            ctx.json(
                workouts.logSet(
                    ctx.user(),
                    ctx.uuidParam("id"),
                    ctx.uuidParam("exerciseId"),
                    ctx.intParam("setIndex"),
                    ctx.body<LogSetRequest>(),
                    ctx.studentParam(),
                ),
            )
        }
        app.post("/api/sessions/{id}/workout/exercises") { ctx ->
            ctx.json(workouts.addExercise(ctx.user(), ctx.uuidParam("id"), ctx.body<ProgramExerciseInput>(), ctx.studentParam(), ctx.queryParam("allStudents") == "true"))
        }
        app.put("/api/sessions/{id}/workout/exercises/{exerciseId}") { ctx ->
            ctx.json(
                workouts.updateExercise(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("exerciseId"), ctx.body<WorkoutExerciseUpdate>(), ctx.studentParam(), ctx.queryParam("allStudents") == "true"),
            )
        }
        app.delete("/api/sessions/{id}/workout/exercises/{exerciseId}") { ctx ->
            ctx.json(workouts.removeExercise(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("exerciseId"), ctx.studentParam(), ctx.queryParam("allStudents") == "true"))
        }
        app.post("/api/sessions/{id}/workout/exercises/{exerciseId}/move") { ctx ->
            ctx.json(workouts.moveExercise(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("exerciseId"), ctx.body<MoveExerciseRequest>(), ctx.studentParam(), ctx.queryParam("allStudents") == "true"))
        }
        app.delete("/api/sessions/{id}/workout/exercises/{exerciseId}/sets/{setIndex}") { ctx ->
            ctx.json(workouts.deleteSet(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("exerciseId"), ctx.intParam("setIndex"), ctx.studentParam()))
        }

        app.get("/api/personal-workouts") { ctx -> ctx.json(personal.list(ctx.user(), ctx.timeQuery("from"), ctx.timeQuery("to"))) }
        app.post("/api/personal-workouts") { ctx -> ctx.status(201).json(personal.create(ctx.user(), ctx.body<PersonalWorkoutRequest>())) }
        app.get("/api/personal-workouts/{id}") { ctx -> ctx.json(personal.get(ctx.user(), ctx.uuidParam("id"))) }
        app.put("/api/personal-workouts/{id}") { ctx -> ctx.json(personal.move(ctx.user(), ctx.uuidParam("id"), ctx.body<PersonalWorkoutMove>())) }
        app.delete("/api/personal-workouts/{id}") { ctx ->
            personal.delete(ctx.user(), ctx.uuidParam("id"))
            ctx.status(204)
        }
        app.post("/api/personal-workouts/{id}/done") { ctx ->
            ctx.json(personal.setDone(ctx.user(), ctx.uuidParam("id"), ctx.body<PersonalWorkoutDone>()))
        }
        app.put("/api/personal-workouts/{id}/exercises/{exerciseId}/sets/{setIndex}") { ctx ->
            ctx.json(personal.logSet(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("exerciseId"), ctx.intParam("setIndex"), ctx.body<LogSetRequest>()))
        }
        app.delete("/api/personal-workouts/{id}/exercises/{exerciseId}/sets/{setIndex}") { ctx ->
            ctx.json(personal.deleteSet(ctx.user(), ctx.uuidParam("id"), ctx.uuidParam("exerciseId"), ctx.intParam("setIndex")))
        }
        app.get("/api/relationships/{id}/personal-workouts") { ctx -> ctx.json(personal.forTrainer(ctx.user(), ctx.uuidParam("id"))) }
        app.put("/api/relationships/{id}/personal-sharing") { ctx ->
            ctx.json(relationships.setPersonalSharing(ctx.user(), ctx.uuidParam("id"), ctx.body<PersonalSharingRequest>()))
        }

        app.get("/api/foods") { ctx -> ctx.json(foods.list(ctx.user())) }
        app.post("/api/foods") { ctx -> ctx.status(201).json(foods.create(ctx.user(), ctx.body<FoodInput>())) }
        app.put("/api/foods/{id}") { ctx -> ctx.json(foods.update(ctx.user(), ctx.uuidParam("id"), ctx.body<FoodInput>())) }
        app.delete("/api/foods/{id}") { ctx ->
            foods.delete(ctx.user(), ctx.uuidParam("id"))
            ctx.status(204)
        }

        app.get("/api/nutrition") { ctx -> ctx.json(nutrition.overview(ctx.user())) }
        app.post("/api/nutrition/calculate") { ctx -> ctx.json(nutrition.calculate(ctx.user(), ctx.body<NutritionSetupRequest>())) }
        app.put("/api/nutrition") { ctx -> ctx.json(nutrition.setup(ctx.user(), ctx.body<NutritionSetupRequest>())) }
        app.delete("/api/nutrition") { ctx -> ctx.json(nutrition.stop(ctx.user())) }
        app.put("/api/nutrition/sharing") { ctx -> ctx.json(nutrition.updateSharing(ctx.user(), ctx.body<NutritionSharingRequest>())) }
        app.post("/api/nutrition/weight") { ctx -> ctx.json(nutrition.addWeight(ctx.user(), ctx.body<NutritionWeightRequest>())) }
        app.put("/api/nutrition/target") { ctx -> ctx.json(nutrition.setTarget(ctx.user(), ctx.body<TargetRequest>())) }
        app.post("/api/nutrition/target/keep") { ctx -> ctx.json(nutrition.keepTarget(ctx.user())) }
        app.get("/api/nutrition/recent") { ctx -> ctx.json(nutrition.recent(ctx.user())) }
        app.get("/api/nutrition/days/{date}") { ctx -> ctx.json(nutrition.day(ctx.user(), parseDate(ctx.pathParam("date")))) }
        app.post("/api/nutrition/days/{date}/copy") { ctx ->
            ctx.json(nutrition.copyDay(ctx.user(), parseDate(ctx.pathParam("date")), ctx.body<CopyDayRequest>()))
        }
        app.post("/api/nutrition/log") { ctx -> ctx.status(201).json(nutrition.log(ctx.user(), ctx.body<FoodLogRequest>())) }
        app.put("/api/nutrition/log/{id}") { ctx ->
            ctx.json(nutrition.updateLog(ctx.user(), ctx.uuidParam("id"), ctx.body<FoodLogRequest>()))
        }
        app.delete("/api/nutrition/log/{id}") { ctx ->
            nutrition.deleteLog(ctx.user(), ctx.uuidParam("id"))
            ctx.status(204)
        }

        app.get("/api/relationships/{id}/nutrition") { ctx ->
            ctx.json(nutrition.forTrainer(ctx.user(), ctx.uuidParam("id"), ctx.queryParam("days")?.toIntOrNull() ?: 14))
        }
        app.get("/api/relationships/{id}/nutrition/days/{date}") { ctx ->
            ctx.json(nutrition.dayForTrainer(ctx.user(), ctx.uuidParam("id"), parseDate(ctx.pathParam("date"))))
        }
        app.put("/api/relationships/{id}/nutrition/target") { ctx ->
            ctx.json(nutrition.setByTrainer(ctx.user(), ctx.uuidParam("id"), ctx.body<TargetRequest>()))
        }
        app.post("/api/relationships/{id}/nutrition/target/approve") { ctx ->
            ctx.json(nutrition.approve(ctx.user(), ctx.uuidParam("id"), ctx.body<ApproveTargetRequest>()))
        }
        app.post("/api/relationships/{id}/nutrition/target/keep") { ctx ->
            ctx.json(nutrition.keepByTrainer(ctx.user(), ctx.uuidParam("id")))
        }

        app.exception(ApiException::class.java) { e, ctx ->
            ctx.status(e.status).json(ErrorBody(ErrorDetail(e.code, e.message ?: "")))
        }
        app.exception(Exception::class.java) { e, ctx ->
            log.error("İşlenmeyen hata: {} {}", ctx.method(), ctx.path(), e)
            ctx.status(500).json(ErrorBody(ErrorDetail("internal_error", "Beklenmeyen bir hata oluştu")))
        }
    }
}

private fun Context.user(): User = attribute<User>(USER_ATTR) ?: throw unauthorized()

private inline fun <reified T : Any> Context.body(): T = try {
    bodyAsClass(T::class.java)
} catch (e: Exception) {
    throw badRequest("invalid_body", "İstek gövdesi okunamadı")
}

/** Verilecek içerik yoksa 204. */
private fun Context.jsonOrEmpty(body: Any?) {
    if (body == null) status(204) else json(body)
}

private fun Context.uuidParam(name: String): UUID = try {
    UUID.fromString(pathParam(name))
} catch (e: IllegalArgumentException) {
    throw badRequest("invalid_id", "Geçersiz kimlik")
}

private fun Context.intParam(name: String): Int =
    pathParam(name).toIntOrNull() ?: throw badRequest("invalid_param", "$name sayı olmalı")

private fun Context.timeQuery(name: String): OffsetDateTime? = queryParam(name)?.let {
    try {
        OffsetDateTime.parse(it)
    } catch (e: DateTimeParseException) {
        throw badRequest("invalid_time", "$name ISO-8601 biçiminde olmalı (ör. 2026-01-05T00:00:00+03:00)")
    }
}

private fun parseDate(text: String): LocalDate = try {
    LocalDate.parse(text)
} catch (_: DateTimeParseException) {
    throw badRequest("invalid_date", "Tarih YYYY-AA-GG biçiminde olmalı")
}

/** Grup dersinde hocanın hangi öğrencinin antrenmanıyla çalıştığı. */
private fun Context.studentParam(): UUID? = uuidQuery("studentId")

/** Boşsa yönetilen bütün şubeler. */
private fun Context.gymQuery(): UUID? = uuidQuery("gymId")

private fun Context.uuidQuery(name: String): UUID? = queryParam(name)?.let {
    try {
        UUID.fromString(it)
    } catch (e: IllegalArgumentException) {
        throw badRequest("invalid_id", "Geçersiz kimlik")
    }
}
