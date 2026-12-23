package com.flux.engine.persistence

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration

/**
 * F4.2 database (P13/P15): tasks, durable ranges, and the
 * publication journal.
 *
 * Version 1 is the first shipped schema. No destructive
 * migration fallback is configured anywhere (fail-closed):
 * the first schema change must add a tested [Migration]
 * here and to [MIGRATIONS] before the version bumps; opening
 * a newer database with older code throws rather than
 * discarding durable state.
 */
@Database(
    entities = [
        FluxTaskEntity::class,
        FluxDurableRangeEntity::class,
        FluxPublicationJournalEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class FluxDatabase : RoomDatabase() {

    abstract fun tasks(): FluxTaskDao

    abstract fun ranges(): FluxRangeDao

    abstract fun publications(): FluxPublicationDao

    companion object {

        val MIGRATIONS: Array<Migration> = emptyArray()

        fun create(context: Context): FluxDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                FluxDatabase::class.java,
                "flux.db"
            )
                .addMigrations(*MIGRATIONS)
                .build()
    }
}
