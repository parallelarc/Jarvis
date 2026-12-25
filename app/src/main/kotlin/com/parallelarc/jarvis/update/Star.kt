package com.parallelarc.jarvis.update

import android.content.Context
import android.content.Intent
import android.net.Uri

const val REPO_URL = "https://github.com/parallelarc/Jarvis"
const val NEW_ISSUE_URL = "$REPO_URL/issues/new"
const val NEW_DISCUSSION_URL = "$REPO_URL/issues"

fun openLink(context: Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
