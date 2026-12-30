package com.camnam.app.ui.sos

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import com.camnam.app.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

data class SosPermissionSnapshot(
    val hasSendSms: Boolean = false,
    val hasCallPhone: Boolean = false,
    val hasLocation: Boolean = false,
)

sealed interface PickedContactResult {
    data class Success(val name: String, val phone: String) : PickedContactResult
    data object Failed : PickedContactResult
}

interface SosEnvironmentProvider {
    fun readPermissions(): SosPermissionSnapshot
    suspend fun resolvePickedContact(uriString: String): PickedContactResult
}

/**
 * Android implementation of [SosEnvironmentProvider] reading SOS runtime permissions and
 * safely resolving temporary `ACTION_PICK` phone URIs off the main thread (`Dispatchers.IO`).
 */
@Singleton
class AndroidSosEnvironmentProvider @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : SosEnvironmentProvider {

    override fun readPermissions(): SosPermissionSnapshot {
        val sendSms = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS,
        ) == PackageManager.PERMISSION_GRANTED
        val callPhone = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CALL_PHONE,
        ) == PackageManager.PERMISSION_GRANTED
        val fineLoc = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val coarseLoc = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        return SosPermissionSnapshot(
            hasSendSms = sendSms,
            hasCallPhone = callPhone,
            hasLocation = fineLoc || coarseLoc,
        )
    }

    override suspend fun resolvePickedContact(uriString: String): PickedContactResult =
        withContext(ioDispatcher) {
            try {
                val uri = Uri.parse(uriString)
                val validAuthority = uri.authority == ContactsContract.AUTHORITY ||
                    uri.authority == "contacts"
                if (uri.scheme != ContentResolver.SCHEME_CONTENT || !validAuthority) {
                    return@withContext PickedContactResult.Failed
                }
                val projection = arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                )
                context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use PickedContactResult.Failed
                    val nameIdx = cursor.getColumnIndex(
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    )
                    val numberIdx = cursor.getColumnIndex(
                        ContactsContract.CommonDataKinds.Phone.NUMBER,
                    )
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty().trim() else ""
                    val number = if (numberIdx >= 0) cursor.getString(numberIdx).orEmpty().trim() else ""
                    if (number.isEmpty()) {
                        PickedContactResult.Failed
                    } else {
                        PickedContactResult.Success(name = name, phone = number)
                    }
                } ?: PickedContactResult.Failed
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                PickedContactResult.Failed
            }
        }
}
