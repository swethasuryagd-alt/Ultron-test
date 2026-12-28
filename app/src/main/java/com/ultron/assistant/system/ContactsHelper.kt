package com.ultron.assistant.system

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.SmsManager
import android.os.Build
import androidx.core.content.ContextCompat

class ContactsHelper(private val context: Context) {
    data class ContactMatch(val name: String, val phone: String)

    fun findContact(query: String): ContactMatch? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val clean = query.trim()
        if (clean.isEmpty()) return null
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("%$clean%")
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            projection,
            selection,
            args,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(0).orEmpty()
                val num = cursor.getString(1).orEmpty()
                if (num.isNotBlank()) return ContactMatch(name, num)
            }
        }
        return null
    }

    fun placeConfirmedCall(phone: String): Pair<Boolean, String> {
        val intent = if (ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE)
            == PackageManager.PERMISSION_GRANTED
        ) {
            Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(phone)}"))
        } else {
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(phone)}"))
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true to "Calling $phone."
        } catch (e: Exception) {
            false to "Could not start call."
        }
    }

    @Suppress("DEPRECATION")
    fun sendConfirmedSms(phone: String, message: String): Pair<Boolean, String> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(phone)}")).apply {
                putExtra("sms_body", message)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            return try {
                context.startActivity(intent)
                true to "Opened SMS composer to send your message."
            } catch (_: Exception) {
                false to "SMS permission missing."
            }
        }
        return try {
            val manager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                SmsManager.getDefault()
            }
            manager.sendTextMessage(phone, null, message, null, null)
            true to "SMS sent."
        } catch (e: Exception) {
            false to "Could not send SMS: ${e.message}"
        }
    }
}
