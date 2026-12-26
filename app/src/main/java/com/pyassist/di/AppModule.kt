package com.pyassist.di

import android.content.Context
import androidx.room.Room
import com.pyassist.data.db.AppDatabase
import com.pyassist.data.db.DeviceDao
import com.pyassist.data.db.NodeDao
import com.pyassist.data.db.PackageDao
import com.pyassist.data.db.PyBusStateDao
import com.pyassist.data.db.RunLogDao
import com.pyassist.data.db.ScriptDao
import com.pyassist.data.db.TriggerDao
import com.pyassist.data.db.TriggerLogDao
import com.pyassist.data.db.WorkflowDao
import com.pyassist.data.db.WorkflowRunDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Hilt 模块：提供 AppDatabase 与各 Dao。 */
@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideAppDatabase(@ApplicationContext ctx: Context): AppDatabase =
        Room.databaseBuilder(ctx, AppDatabase::class.java, "pyassist.db")
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19, AppDatabase.MIGRATION_19_20, AppDatabase.MIGRATION_20_21, AppDatabase.MIGRATION_21_22, AppDatabase.MIGRATION_22_23, AppDatabase.MIGRATION_23_24, AppDatabase.MIGRATION_24_25, AppDatabase.MIGRATION_25_26, AppDatabase.MIGRATION_26_27, AppDatabase.MIGRATION_27_28, AppDatabase.MIGRATION_28_29, AppDatabase.MIGRATION_29_30, AppDatabase.MIGRATION_30_31, AppDatabase.MIGRATION_31_32, AppDatabase.MIGRATION_32_33)
            // 主进程与 :py 进程（Agent/脚本桥写库）共用同一库文件：开跨进程失效通知，
            // 否则 :py 写入（如 AI 建脚本/触发器）主进程 Room Flow 不刷新，列表要杀进程重进才更新
            .enableMultiInstanceInvalidation()
            .build()

    @Provides
    fun provideScriptDao(db: AppDatabase): ScriptDao = db.scriptDao()

    @Provides
    fun provideTriggerDao(db: AppDatabase): TriggerDao = db.triggerDao()

    @Provides
    fun provideTriggerLogDao(db: AppDatabase): TriggerLogDao = db.triggerLogDao()

    @Provides
    fun provideProposalDao(db: AppDatabase): com.pyassist.data.db.ProposalDao = db.proposalDao()

    @Provides
    fun provideRunLogDao(db: AppDatabase): RunLogDao = db.runLogDao()

    @Provides
    fun provideRunStepDao(db: AppDatabase): com.pyassist.data.db.RunStepDao = db.runStepDao()

    @Provides
    fun providePackageDao(db: AppDatabase): PackageDao = db.packageDao()

    @Provides
    fun providePyBusStateDao(db: AppDatabase): PyBusStateDao = db.pybusStateDao()

    @Provides
    fun provideNodeDao(db: AppDatabase): NodeDao = db.nodeDao()

    @Provides
    fun provideWorkflowDao(db: AppDatabase): WorkflowDao = db.workflowDao()

    @Provides
    fun provideWorkflowRunDao(db: AppDatabase): WorkflowRunDao = db.workflowRunDao()

    @Provides
    fun provideDeviceDao(db: AppDatabase): DeviceDao = db.deviceDao()

    @Provides
    fun provideSkillDao(db: AppDatabase): com.pyassist.data.db.SkillDao = db.skillDao()

    @Provides
    fun provideChatSessionDao(db: AppDatabase): com.pyassist.data.db.ChatSessionDao = db.chatSessionDao()

    @Provides
    fun provideChatMessageDao(db: AppDatabase): com.pyassist.data.db.ChatMessageDao = db.chatMessageDao()

    @Provides
    fun provideSceneDao(db: AppDatabase): com.pyassist.data.db.SceneDao = db.sceneDao()

    @Provides
    fun provideWatchlistDao(db: AppDatabase): com.pyassist.data.db.WatchlistDao = db.watchlistDao()

    @Provides
    fun providePersonaDao(db: AppDatabase): com.pyassist.data.db.PersonaDao = db.personaDao()

    @Provides
    fun provideJobDao(db: AppDatabase): com.pyassist.data.db.JobDao = db.jobDao()

    @Provides
    fun provideWatchDao(db: AppDatabase): com.pyassist.data.db.WatchDao = db.watchDao()
}
