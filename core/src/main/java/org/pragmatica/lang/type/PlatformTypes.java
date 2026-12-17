/*
 *  Copyright (c) 2026 Sergiy Yevtushenko.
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
 *
 */
package org.pragmatica.lang.type;

/// Placeholder predicate (red-first commit): the java.lang / java.util prefix list this type replaces.
public sealed interface PlatformTypes {
    static boolean isPlatformClass(String className) {
        return className.startsWith("java.lang.") || className.startsWith("java.util.");
    }

    record unused() implements PlatformTypes {}
}
