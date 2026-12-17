package com.barberflow.app

import android.app.Application
import android.content.Context
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.messaging.StoppedWithoutWarning
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@HiltAndroidApp
class BarberFlowApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Contador "parou sem avisar" (só lê/grava um arquivo pequeno; nunca lança e nunca impede o app de abrir).
        try {
            StoppedWithoutWarning.onAppCreate(this, BuildConfig.VERSION_CODE)
        } catch (_: Exception) {
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
object LocalDataModule {
    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): AppDatabase = AppDatabase.open(context)
}
