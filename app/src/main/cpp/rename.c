#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#ifdef __APPLE__
#include <stdio.h>
#else
#include <linux/fs.h>
#include <sys/syscall.h>
#endif
#include <unistd.h>

// Both byte arrays are NUL-terminated standard UTF-8 filesystem paths.
JNIEXPORT jint JNICALL
Java_com_example_movetasker_storage_LocalNoReplaceRename_renameNative(
        JNIEnv *env, jobject self, jbyteArray from, jbyteArray to) {
    jbyte *source = (*env)->GetByteArrayElements(env, from, NULL);
    if (source == NULL) return ENOMEM;
    jbyte *target = (*env)->GetByteArrayElements(env, to, NULL);
    int error = ENOMEM;
    if (target != NULL) {
        // The libc wrapper was added in API 30. The syscall also works on older kernels
        // that implement RENAME_NOREPLACE, including Android's emulated storage.
#ifdef __APPLE__
        int result = renamex_np((const char *)source, (const char *)target, RENAME_EXCL);
#else
        long result = syscall(SYS_renameat2, AT_FDCWD, source, AT_FDCWD, target, RENAME_NOREPLACE);
#endif
        error = result == 0 ? 0 : errno;
        if (error == EEXIST || error == ENOTEMPTY) error = -1;
        else if (error == ENOSYS || error == EOPNOTSUPP || error == EINVAL || error == EXDEV) error = -2;
        (*env)->ReleaseByteArrayElements(env, to, target, JNI_ABORT);
    }
    (*env)->ReleaseByteArrayElements(env, from, source, JNI_ABORT);
    return error;
}
