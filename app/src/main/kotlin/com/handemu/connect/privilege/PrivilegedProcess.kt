package com.handemu.connect.privilege

import java.util.concurrent.TimeUnit

/** 一条持有中、可持续读写的提权进程，用于部署文件和托管 scrcpy。 */
data class PrivilegedProcess(val process: Process, val channel: PrivilegeChannel)
