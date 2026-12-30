package app.pt

import app.pt.auth.DevTokenVerifier
import app.pt.auth.FirebaseTokenVerifier
import app.pt.auth.TokenVerifier
import app.pt.config.AppConfig
import app.pt.config.AuthMode
import app.pt.credits.CreditService
import app.pt.db.Database
import app.pt.gyms.ClassService
import app.pt.gyms.GymManagerService
import app.pt.gyms.GymReportService
import app.pt.gyms.GymScheduleService
import app.pt.gyms.GymService
import app.pt.health.ParqService
import app.pt.measurements.MeasurementService
import app.pt.notifications.ExpoPushSender
import app.pt.nutrition.FoodService
import app.pt.nutrition.NutritionService
import app.pt.notifications.NotificationService
import app.pt.notifications.PushSender
import app.pt.programs.PersonalWorkoutService
import app.pt.programs.ProgramService
import app.pt.programs.ProgressService
import app.pt.programs.WorkoutService
import app.pt.relationships.InviteService
import app.pt.relationships.RelationshipService
import app.pt.relationships.TrainerNoteService
import app.pt.sessions.AvailabilityService
import app.pt.sessions.SessionService
import app.pt.users.AccountService
import app.pt.users.UserService
import org.koin.dsl.module
import java.time.Clock

fun appModule(config: AppConfig, database: Database, clock: Clock = Clock.systemUTC()) = module {
    single { config }
    single { database }
    single { database.dsl }
    single { clock }
    single<TokenVerifier> {
        when (config.authMode) {
            AuthMode.DEV -> DevTokenVerifier()
            AuthMode.FIREBASE -> FirebaseTokenVerifier(
                config.firebaseCredentials ?: error("AUTH_MODE=firebase için FIREBASE_CREDENTIALS gerekli"),
            )
        }
    }
    single { UserService(get(), linkDevAccounts = config.authMode == AuthMode.FIREBASE && !config.isProduction) }
    single { CreditService(get(), get()) }
    single { RelationshipService(get(), get(), get()) }
    single { InviteService(get(), get(), config.inviteLinkBase) }
    single { SessionService(get(), get(), get(), get()) }
    single { ProgramService(get()) }
    single { WorkoutService(get(), get()) }
    single { MeasurementService(get(), get(), get()) }
    single { ParqService(get(), get(), get()) }
    single { ProgressService(get(), get(), get()) }
    single { AvailabilityService(get(), get(), get()) }
    single { GymService(get(), get()) }
    single { ClassService(get(), get(), get()) }
    single { GymScheduleService(get(), get(), get(), get()) }
    single { GymReportService(get(), get(), get(), get(), get()) }
    single { GymManagerService(get(), get(), get()) }
    single { TrainerNoteService(get(), get(), get()) }
    single { FoodService(get(), get()) }
    single { NutritionService(get(), get(), get(), config.nutritionTrainerTargets) }
    single { PersonalWorkoutService(get(), get(), get()) }
    single { AccountService(get(), get(), get()) }
    single<PushSender> { ExpoPushSender(config.expoAccessToken) }
    single { NotificationService(get(), get(), get()) }
    single { ApiServer(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), app.pt.web.PublicPages(config.publicInfo), app.pt.web.AppVersionGate(config.minAppVersion)) }
    single { Jobs(get(), get(), get(), get()) }
}
