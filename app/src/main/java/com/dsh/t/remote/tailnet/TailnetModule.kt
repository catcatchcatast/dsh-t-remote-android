/*
 * DSH T-remote: Android remote client for DeepSeek Harness
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.dsh.t.remote.tailnet

import android.content.Context
import com.dsh.t.remote.network.TailnetSshRouteProvider
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object TailnetModule {
    @Provides
    @Singleton
    fun provideTsnetRuntime(@ApplicationContext context: Context): TsnetRuntime = TsnetRuntime(context)

    @Provides
    fun provideTailnetSshRouteProvider(runtime: TsnetRuntime): TailnetSshRouteProvider = runtime
}
