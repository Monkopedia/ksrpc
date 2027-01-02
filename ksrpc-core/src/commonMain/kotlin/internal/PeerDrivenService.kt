/*
 * Copyright (C) 2026 Jason Monk <monkopedia@gmail.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.monkopedia.ksrpc.internal

import com.monkopedia.ksrpc.annotation.KsrpcInternal

/**
 * A hosted service that only exists to be called by the peer, while something on this side waits
 * for those calls. It is closed as soon as the peer can't call it anymore. Other services stay
 * open until the requests that were already received are finished, as those may use them.
 *
 * Its `close()` must not close the connection, which waits for it.
 */
@KsrpcInternal
interface PeerDrivenService
