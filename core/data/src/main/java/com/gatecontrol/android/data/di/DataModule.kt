package com.gatecontrol.android.data.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.LastOwner
import com.gatecontrol.android.data.PiholeLeftovers
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.SetupRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "gatecontrol_settings",
    produceMigrations = { listOf(PiholeLeftovers) },
)

@Module
@InstallIn(SingletonComponent::class)
object DataModule {

    @Provides
    @Singleton
    fun provideEncryptedStorage(@ApplicationContext context: Context): EncryptedStorage =
        EncryptedStorage(context)

    @Provides
    @Singleton
    fun provideDataStore(@ApplicationContext context: Context): DataStore<Preferences> =
        context.dataStore

    @Provides
    @Singleton
    fun provideSetupRepository(@ApplicationContext context: Context, storage: EncryptedStorage): SetupRepository =
        SetupRepository(storage, KeptOwner(context))

    /** Outside the encrypted storage: it is there for the moments when that cannot be read. */
    private class KeptOwner(context: Context) : LastOwner {
        private val prefs = context.getSharedPreferences("sign_in_owner", Context.MODE_PRIVATE)
        private var known = prefs.getString("last", null)

        override var owner: String?
            @Synchronized get() = known
            @Synchronized set(value) {
                known = value
                prefs.edit().putString("last", value).commit()
            }
    }

    @Provides
    @Singleton
    fun provideSettingsRepository(dataStore: DataStore<Preferences>): SettingsRepository =
        SettingsRepository(dataStore)
}
