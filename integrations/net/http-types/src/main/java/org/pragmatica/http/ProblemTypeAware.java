/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.http;

import org.pragmatica.lang.Cause;


/// Mixin interface for `Cause` types that name their own problem type (#2791, ruling C-2791-1 condition 4).
///
/// The derived URN ([ProblemType#of(Cause)]) is the default; a cause implementing this interface replaces it with the
/// absolute URI it declares. A declaration that is not an absolute URI is ignored and the problem type is
/// `about:blank`: a malformed override never reaches the wire. A sibling of [HttpStatusAware].
public interface ProblemTypeAware extends Cause {
    /// The absolute URI that identifies this cause's problem type.
    String problemType();
}
