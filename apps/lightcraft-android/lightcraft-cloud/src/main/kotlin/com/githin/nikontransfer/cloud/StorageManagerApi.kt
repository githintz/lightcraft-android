package com.githin.nikontransfer.cloud

/**
 * Changes only the library's storage manager (Shutterkeep) makes: adding and removing the
 * library's accounts, their settings, emptying an account, making a library. Apps linked to the
 * library (Shutterlink, LightCraft) store and read files in it, where those settings say, and
 * never call these: using one without opting in is a compile error. See Shutterkeep's
 * `docs/STORAGE.md`.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Only the library's storage manager (Shutterkeep) changes its accounts and their settings; linked apps store and read files only.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS, AnnotationTarget.CONSTRUCTOR)
annotation class StorageManagerApi
