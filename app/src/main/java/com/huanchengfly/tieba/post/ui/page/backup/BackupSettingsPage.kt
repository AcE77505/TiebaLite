package com.huanchengfly.tieba.post.ui.page.backup

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import com.huanchengfly.tieba.post.R
import com.huanchengfly.tieba.post.dataStore
import com.huanchengfly.tieba.post.ui.common.prefs.PrefsScreen
import com.huanchengfly.tieba.post.ui.common.prefs.widgets.SwitchPref
import com.huanchengfly.tieba.post.ui.common.prefs.widgets.TextPref
import com.huanchengfly.tieba.post.ui.page.settings.LeadingIcon
import com.huanchengfly.tieba.post.ui.widgets.compose.AvatarIcon
import com.huanchengfly.tieba.post.ui.widgets.compose.BackNavigationIcon
import com.huanchengfly.tieba.post.ui.widgets.compose.MyScaffold
import com.huanchengfly.tieba.post.ui.widgets.compose.Sizes
import com.huanchengfly.tieba.post.ui.widgets.compose.TitleCentredToolbar
import com.huanchengfly.tieba.post.utils.appPreferences
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.navigation.DestinationsNavigator

@OptIn(ExperimentalMaterialApi::class)
@Destination
@Composable
fun BackupSettingsPage(
    navigator: DestinationsNavigator,
) {
    val context = LocalContext.current
    var currentPath by remember {
        mutableStateOf(context.appPreferences.backupPath)
    }

    val pathSummary = remember(currentPath) {
        if (currentPath.isNullOrEmpty()) null
        else {
            val uri = Uri.parse(currentPath)
            runCatching {
                DocumentFile.fromTreeUri(context, uri)?.name
            }.getOrNull()
        }
    }

    val dirPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            context.appPreferences.backupPath = uri.toString()
            currentPath = uri.toString()
        }
    }

    // 整吧备份的导出目录（单独设置）
    var forumPath by remember {
        mutableStateOf(context.appPreferences.forumBackupPath)
    }
    val forumPathSummary = remember(forumPath) {
        if (forumPath.isNullOrEmpty()) null
        else runCatching {
            DocumentFile.fromTreeUri(context, Uri.parse(forumPath!!))?.name
        }.getOrNull()
    }
    val forumDirPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            context.appPreferences.forumBackupPath = uri.toString()
            forumPath = uri.toString()
        }
    }

    MyScaffold(
        backgroundColor = Color.Transparent,
        topBar = {
            TitleCentredToolbar(
                title = {
                    Text(
                        text = stringResource(id = R.string.title_backup_settings),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.h6,
                    )
                },
                navigationIcon = {
                    BackNavigationIcon(onBackPressed = { navigator.navigateUp() })
                },
            )
        },
    ) { paddingValues ->
        PrefsScreen(
            dataStore = context.dataStore,
            dividerThickness = 0.dp,
            modifier = Modifier
                .padding(paddingValues)
                .fillMaxSize(),
        ) {
            prefsItem {
                TextPref(
                    leadingIcon = {
                        LeadingIcon {
                            AvatarIcon(
                                icon = Icons.Outlined.Folder,
                                size = Sizes.Small,
                                contentDescription = null,
                            )
                        }
                    },
                    enabled = true,
                    title = stringResource(id = R.string.title_backup_path),
                    summary = if (pathSummary != null)
                        pathSummary
                    else
                        stringResource(id = R.string.summary_backup_path_not_set),
                    onClick = { dirPickerLauncher.launch(null) },
                )
            }
            prefsItem {
                SwitchPref(
                    key = "backup_save_videos",
                    leadingIcon = {
                        LeadingIcon {
                            AvatarIcon(
                                icon = Icons.Outlined.Videocam,
                                size = Sizes.Small,
                                contentDescription = null,
                            )
                        }
                    },
                    title = stringResource(id = R.string.title_backup_save_videos),
                    summary = stringResource(id = R.string.summary_backup_save_videos),
                )
            }

            // ── 整吧备份 ──────────────────────────────────────────────────
            prefsItem {
                TextPref(
                    leadingIcon = {
                        LeadingIcon {
                            AvatarIcon(
                                icon = Icons.Outlined.Folder,
                                size = Sizes.Small,
                                contentDescription = null,
                            )
                        }
                    },
                    enabled = true,
                    title = stringResource(id = R.string.title_forum_backup_path),
                    summary = forumPathSummary
                        ?: stringResource(id = R.string.summary_forum_backup_path_not_set),
                    onClick = { forumDirPickerLauncher.launch(null) },
                )
            }
            prefsItem {
                TextPref(
                    leadingIcon = {
                        LeadingIcon {
                            AvatarIcon(
                                icon = Icons.Outlined.Info,
                                size = Sizes.Small,
                                contentDescription = null,
                            )
                        }
                    },
                    enabled = false,
                    darkenOnDisable = true,
                    title = stringResource(id = R.string.summary_forum_backup_working_dir),
                    summary = stringResource(id = R.string.msg_forum_backup_config_hint),
                )
            }
            prefsItem {
                SwitchPref(
                    key = "forum_backup_offline_skip_missing_avatar",
                    leadingIcon = {
                        LeadingIcon {
                            AvatarIcon(
                                icon = Icons.Outlined.Person,
                                size = Sizes.Small,
                                contentDescription = null,
                            )
                        }
                    },
                    title = stringResource(id = R.string.title_forum_backup_skip_missing_avatar),
                    defaultChecked = true,
                    summary = stringResource(id = R.string.summary_forum_backup_skip_missing_avatar),
                )
            }
        }
    }
}
