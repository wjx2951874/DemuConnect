#!/system/bin/sh
# 安装时提示：这个模块是给"常插电的被控端"用的。
ui_print " "
ui_print "  Demu 后台保活已安装"
ui_print "  作用：免 Doze / 后台不限 / 待机桶 active / OOM 锁定"
ui_print "  适合：长期插电、当被控端的那台设备"
ui_print "  提醒：后台更彻底意味着耗电会略升，别装在日常主力机上"
ui_print "  卸载：KernelSU/Magisk 里移除模块，会自动还原系统设置"
ui_print " "
