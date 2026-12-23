/*
 * LineageOS (Waydroid 版) の init は、カーネルが /dev を用意済みだと第1段階で止まる。
 * 第1段階の代わりに必要なファイルシステムをマウントし、第2段階から始める。
 */
#include <stdio.h>
#include <stdlib.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <unistd.h>

#define RESTRICTED (MS_NOEXEC | MS_NOSUID | MS_NODEV)

static void mount_at(const char *type, const char *path, unsigned long flags, const char *options)
{
	mkdir(path, 0755);
	if (mount(type, path, type, flags, options))
		perror(path);
}

int main(void)
{
	umask(0);
	clearenv();
	setenv("PATH", "/product/bin:/apex/com.android.runtime/bin:/system/bin:/system_ext/bin:"
		       "/system/xbin:/vendor/bin", 1);
	setenv("FIRST_STAGE_STARTED_AT", "1", 1);
	setenv("SELINUX_STARTED_AT", "1", 1);
	mount_at("proc", "/proc", 0, "hidepid=2,gid=3009");
	mount_at("sysfs", "/sys", 0, NULL);
	mount_at("devpts", "/dev/pts", 0, NULL);
	mkdir("/dev/socket", 0755);
	mount_at("tmpfs", "/mnt", RESTRICTED, "mode=0755,uid=0,gid=1000");
	mkdir("/mnt/vendor", 0755);
	mkdir("/mnt/product", 0755);
	mount_at("tmpfs", "/debug_ramdisk", RESTRICTED, "mode=0755,uid=0,gid=0");
	execl("/system/bin/init", "/system/bin/init", "second_stage", NULL);
	perror("/system/bin/init");
	return 1;
}
