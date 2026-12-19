/*
 * Copyright (C) 2026 Pelita
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.launcher3.smartspace

import com.android.launcher3.model.data.ItemInfo
import dagger.Module
import dagger.Provides
import dagger.multibindings.ElementsIntoSet
import javax.inject.Named

@Module
abstract class SmartspaceModule {

    companion object {
        @Provides
        @JvmStatic
        @ElementsIntoSet
        @Named("MODEL_ITEMS")
        fun provideSmartspaceItems(controller: SmartspaceModelController): Set<ItemInfo> =
            controller.getModelItems()
    }
}
