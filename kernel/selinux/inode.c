#include <linux/errno.h>
#include <linux/err.h>
#include <linux/fs.h>
#include <linux/uaccess.h>

#include "objsec.h"
#include "selinux/selinux.h"
#include "klog.h"

struct inode_security_struct *ksu_selinux_inode(const struct inode *inode)
{
    return selinux_inode(inode);
}

struct superblock_security_struct *ksu_selinux_superblock(const struct super_block *sb)
{
#if LINUX_VERSION_CODE < KERNEL_VERSION(5, 13, 0)
    return sb->s_security;
#else
    return selinux_superblock(sb);
#endif
}
