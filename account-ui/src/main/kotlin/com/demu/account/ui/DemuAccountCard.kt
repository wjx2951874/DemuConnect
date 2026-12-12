package com.demu.account.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.ChevronForward
import top.yukonga.miuix.kmp.icon.extended.Contacts
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 账户卡：
 * - 未登录：文字入口 + 右侧箭头，不放大头像；
 * - 已登录：头像 + 昵称 + 用户名，整卡可点；
 * - `large=true` 用于账户信息二级页：80dp 头像、24dp 内边距、24dp 圆角。
 * - 头像走 `avatar` 插槽，没传则自动用主题色首字母兜底。
 */
@Composable
fun DemuAccountCard(
    profile: DemuProfile?,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    large: Boolean = false,
    loginTitle: String = "登录 / 注册 Demu 账户",
    loginSubtitle: String = "登录后可跨设备同步账户配置",
    avatar: (@Composable (Dp) -> Unit)? = null,
) {
    val cardModifier = modifier.fillMaxWidth()
    if (profile == null) {
        if (onClick != null) {
            Card(modifier = cardModifier, onClick = onClick) {
                LoginRow(loginTitle, loginSubtitle)
            }
        } else {
            Card(modifier = cardModifier) {
                LoginRow(loginTitle, loginSubtitle)
            }
        }
    } else {
        val avatarSize = if (large) 80.dp else 48.dp
        val row: @Composable () -> Unit = {
            ProfileRow(profile, large, avatarSize, avatar)
        }
        if (onClick != null) {
            Card(
                modifier = cardModifier,
                cornerRadius = if (large) 24.dp else 16.dp,
                onClick = onClick,
            ) { row() }
        } else {
            Card(
                modifier = cardModifier,
                cornerRadius = if (large) 24.dp else 16.dp,
            ) { row() }
        }
    }
}

@Composable
private fun LoginRow(title: String, subtitle: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 80.dp)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(3.dp))
            Text(
                text = subtitle,
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.55f),
            )
        }
        Icon(
            imageVector = MiuixIcons.ChevronForward,
            contentDescription = null,
            tint = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.4f),
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun ProfileRow(
    profile: DemuProfile,
    large: Boolean,
    avatarSize: Dp,
    avatar: (@Composable (Dp) -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = if (large) 128.dp else 80.dp)
            .padding(
                horizontal = if (large) 24.dp else 16.dp,
                vertical = if (large) 24.dp else 14.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val bitmap = remember(profile.avatarUrl) { DemuAvatarDecoder.decode(profile.avatarUrl) }
        Box(
            modifier = Modifier
                .size(avatarSize)
                .clip(CircleShape)
                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            if (avatar != null) {
                avatar(avatarSize)
            } else if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = profile.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(
                    text = profile.displayName.take(1).ifBlank { "D" },
                    fontSize = if (large) 30.sp else 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = MiuixTheme.colorScheme.primary,
                )
            }
        }
        Spacer(Modifier.width(if (large) 18.dp else 14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = profile.displayName.ifBlank { "Demu 账户" },
                fontSize = if (large) 22.sp else 17.sp,
                fontWeight = if (large) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(if (large) 5.dp else 3.dp))
            Text(
                text = profile.username.ifBlank { "-" },
                fontSize = if (large) 14.sp else 13.sp,
                color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.55f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (large && profile.email.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = profile.email,
                    fontSize = 14.sp,
                    color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.55f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!large) {
            Icon(
                imageVector = MiuixIcons.ChevronForward,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.4f),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * 头像：有 avatar（data URL）就画图，没有就画 Miuix 默认人形图标。
 * [onClick] 传入时点击只触发它（由调用方弹菜单），不再直接打开相册。
 */
@Composable
fun DemuAccountAvatar(
    avatarUrl: String,
    name: String,
    size: Int,
    onClick: (() -> Unit)? = null,
) {
    val bitmap = remember(avatarUrl) { DemuAvatarDecoder.decode(avatarUrl) }
    Box(
        modifier = Modifier
            .size(size.dp)
            .clip(CircleShape)
            .background(MiuixTheme.colorScheme.primary)
            .then(
                if (onClick == null) Modifier else Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onClick.invoke() }
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = name,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(size.dp)
                    .clip(CircleShape),
            )
        } else {
            Icon(
                imageVector = MiuixIcons.Contacts,
                contentDescription = null,
                tint = androidx.compose.ui.graphics.Color.White,
                modifier = Modifier.size((size * 0.55f).dp),
            )
        }
    }
}
