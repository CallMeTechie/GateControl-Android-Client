package com.gatecontrol.android.network.di

import android.content.Context
import com.gatecontrol.android.data.MachineFingerprint
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.isStill
import com.gatecontrol.android.network.ApiClientProvider
import com.gatecontrol.android.network.AuthInterceptor
import com.gatecontrol.android.network.ClientPlatform
import com.gatecontrol.android.network.MachineBindingMonitor
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    fun provideAuthInterceptor(
        setupRepository: SetupRepository,
        @ApplicationContext context: Context,
        // Bound by each app: "android" (phone) or "android-tv" (GateControl TV).
        clientPlatform: ClientPlatform,
    ): AuthInterceptor = AuthInterceptor(
        // a token the server refused for good is no sign-in any more
        tokenProvider = { if (setupRepository.isExpired()) "" else setupRepository.getApiToken() },
        serverUrlProvider = { setupRepository.getServerUrl() },
        versionProvider = {
            try {
                context.packageManager
                    .getPackageInfo(context.packageName, 0)
                    .versionName ?: "1.0.0"
            } catch (_: Exception) {
                "1.0.0"
            }
        },
        platformProvider = { clientPlatform.wire },
        stillSignedIn = { !setupRepository.isExpired() && setupRepository.isStill(it) },
        signInRevision = { setupRepository.revision.value },
    )

    @Provides
    @Singleton
    fun provideApiClientProvider(
        authInterceptor: AuthInterceptor,
        @ApplicationContext context: Context,
        machineFingerprint: MachineFingerprint,
        machineBindingMonitor: MachineBindingMonitor,
    ): ApiClientProvider = ApiClientProvider(authInterceptor, context, machineFingerprint, machineBindingMonitor)
}
