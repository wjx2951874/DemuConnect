package com.handemu.connect.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.demu.account.ui.DemuAccountPage
import com.demu.account.ui.DemuAccountScreen
import com.demu.account.ui.DemuAuthApi
import com.demu.account.ui.DemuAuthSession
import com.handemu.connect.account.DemuAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

@Composable
fun AccountScreen(
    account: DemuAccount,
    onBack: () -> Unit,
) {
    val state by account.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var savingNickname by remember { mutableStateOf(false) }
    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    val dataUrl = withContext(Dispatchers.IO) { readAvatarDataUrl(context, uri) }
                    account.updateAvatar(dataUrl)
                }.onSuccess {
                    Toast.makeText(context, "头像已同步到 Demu 账户", Toast.LENGTH_SHORT).show()
                }.onFailure {
                    Toast.makeText(context, "头像同步失败：${it.message ?: "网络异常"}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    BackHandler { onBack() }
    if (state.loggedIn) {
        DemuAccountPage(
            profile = account.profile(),
            onBack = onBack,
            onLogout = { account.logout() },
            onUpdateNickname = { nickname ->
                if (!savingNickname) {
                    savingNickname = true
                    scope.launch {
                        runCatching { account.updateNickname(nickname) }
                            .onFailure {
                                Toast.makeText(context, it.message ?: "修改昵称失败", Toast.LENGTH_SHORT).show()
                            }
                        savingNickname = false
                    }
                }
            },
            onPickAvatar = { runCatching { avatarPicker.launch("image/*") } },
            onSendEmailCode = { target, newEmail ->
                account.sendChangeEmailCode(target, newEmail)
            },
            onChangeEmail = { oldCode, newCode, newEmail ->
                account.changeEmail(oldCode, newCode, newEmail)
            },
            onChangePassword = { oldPassword, newPassword ->
                account.changePassword(oldPassword, newPassword)
            },
            onSendResetCode = { account.sendResetCode() },
            onResetPassword = { code, newPassword ->
                account.resetPassword(code, newPassword)
            },
            savingNickname = savingNickname,
            logoutHint = "退出只清除本机登录态，配对记录仍保存在本机。",
            confirmLogoutOnTap = true,
        )
    } else {
        DemuAccountScreen(
            api = ConnectAuthApi(account),
            embedded = false,
            showRegister = true,
            showReset = true,
            showBrandHeader = false,
            compactTitle = true,
            subtitle = "Demu 互联 · 登录后设备归入账户互联分组，不登录也能局域网配对",
            onLoggedIn = { onBack() },
            onClose = onBack,
        )
    }
}

/** 选图后压到 320px、JPEG 82%，与 DemuSteps 的头像存储格式保持一致。 */
private fun readAvatarDataUrl(context: Context, uri: Uri): String {
    val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        ?: error("无法读取图片")
    val bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: error("无法解析图片")
    val maxSide = 320
    val scale = minOf(maxSide.toFloat() / bitmap.width, maxSide.toFloat() / bitmap.height, 1f)
    val out = if (scale < 1f) {
        Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    } else {
        bitmap
    }
    val bytes = ByteArrayOutputStream().use { stream ->
        out.compress(Bitmap.CompressFormat.JPEG, 82, stream)
        stream.toByteArray()
    }
    return "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
}

/** Connect 登录页直接接入注册与找回密码，不再跳网页。 */
internal class ConnectAuthApi(private val account: DemuAccount) : DemuAuthApi {
    override suspend fun login(identifier: String, password: String): DemuAuthSession =
        account.loginSession(identifier, password)

    override suspend fun sendCode(email: String) {
        account.sendCode(email)
    }

    override suspend fun register(
        email: String,
        password: String,
        username: String,
        code: String,
        nickname: String,
    ): DemuAuthSession = account.register(email, password, username, code, nickname)

    override suspend fun forgotCode(identifier: String) {
        account.forgotCode(identifier)
    }

    override suspend fun resetPassword(identifier: String, code: String, password: String): DemuAuthSession =
        account.resetPassword(identifier, code, password)
}
