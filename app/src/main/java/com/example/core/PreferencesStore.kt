package com.example.core

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.officeCamDataStore by preferencesDataStore(name = "officecam_prefs")

class PreferencesStore(private val context: Context) {

    val localDeviceIdFlow: Flow<String?> = context.officeCamDataStore.data.map { prefs ->
        prefs[KEY_LOCAL_DEVICE_ID]
    }

    val localDeviceNameFlow: Flow<String?> = context.officeCamDataStore.data.map { prefs ->
        prefs[KEY_LOCAL_DEVICE_NAME]
    }

    val lastModeFlow: Flow<OperatingMode> = context.officeCamDataStore.data.map { prefs ->
        OperatingMode.fromRaw(prefs[KEY_LAST_MODE])
    }

    suspend fun setLocalDevice(deviceId: String, deviceName: String) {
        context.officeCamDataStore.edit { prefs ->
            prefs[KEY_LOCAL_DEVICE_ID] = deviceId
            prefs[KEY_LOCAL_DEVICE_NAME] = deviceName
        }
    }

    suspend fun setLastMode(mode: OperatingMode) {
        context.officeCamDataStore.edit { prefs ->
            prefs[KEY_LAST_MODE] = mode.name
        }
    }

    private companion object {
        val KEY_LOCAL_DEVICE_ID = stringPreferencesKey("local_device_id")
        val KEY_LOCAL_DEVICE_NAME = stringPreferencesKey("local_device_name")
        val KEY_LAST_MODE = stringPreferencesKey("last_mode")
    }
}
