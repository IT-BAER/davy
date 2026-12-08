package com.davy.di

import android.content.Context
import com.davy.data.local.dao.FileDao
import com.davy.data.remote.webdav.WebDavFileClient
import com.davy.data.repository.AccountFilesSource
import com.davy.data.repository.FileCacheDirs
import com.davy.data.repository.FileRepository
import com.davy.data.repository.FilesAccountSource
import com.davy.files.FileCacheSettings
import com.davy.files.FileUploadWorker
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class FilesModule {

    @Binds
    abstract fun bindFilesAccountSource(impl: AccountFilesSource): FilesAccountSource

    companion object {
        @Provides
        @Singleton
        fun provideFileCacheDirs(@ApplicationContext context: Context) =
            FileCacheDirs(
                File(context.cacheDir, "files"),
                File(context.noBackupFilesDir, "pins"),
                File(context.noBackupFilesDir, "uploads")
            )

        @Provides
        @Singleton
        fun provideFileRepository(
            @ApplicationContext context: Context,
            fileDao: FileDao,
            source: FilesAccountSource,
            client: WebDavFileClient,
            dirs: FileCacheDirs
        ) = FileRepository(
            fileDao, source, client, dirs,
            cacheLimit = { FileCacheSettings.limitBytes(context) },
            uploadWaiting = { accountId, path -> FileUploadWorker.uploadWaiting(context, accountId, path) }
        )
    }
}
