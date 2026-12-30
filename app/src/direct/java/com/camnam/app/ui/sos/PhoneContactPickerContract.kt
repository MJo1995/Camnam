package com.camnam.app.ui.sos

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import androidx.activity.result.contract.ActivityResultContract

/**
 * Custom contact-picker contract launching `Intent.ACTION_PICK` against
 * [ContactsContract.CommonDataKinds.Phone.CONTENT_TYPE] so Android grants a temporary
 * single-row URI read permission with ZERO `READ_CONTACTS` manifest permission.
 */
class PhoneContactPickerContract : ActivityResultContract<Unit, Uri?>() {

    override fun createIntent(context: Context, input: Unit): Intent =
        Intent(Intent.ACTION_PICK).apply {
            type = ContactsContract.CommonDataKinds.Phone.CONTENT_TYPE
        }

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        if (resultCode == Activity.RESULT_OK) intent?.data else null
}
