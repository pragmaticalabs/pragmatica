package org.pragmatica.cluster.state.kvstore;

import org.pragmatica.consensus.state.StateMachineNotification;
import org.pragmatica.lang.Option;


/// As with [KVCommand], the text of a notification names kind and key, never a value.
public sealed interface KVStoreNotification<K extends StructuredKey> extends StateMachineNotification<KVCommand<K>> {
    record ValuePut<K extends StructuredKey, V>(KVCommand.Put<K, V> cause, Option<V> oldValue) implements KVStoreNotification<K> {
        @Override
        public String toString() {
            return "ValuePut[key=" + cause.key() + "]";
        }
    }

    record ValueGet<K extends StructuredKey, V>(KVCommand.Get<K> cause, Option<V> value) implements KVStoreNotification<K> {
        @Override
        public String toString() {
            return "ValueGet[key=" + cause.key() + "]";
        }
    }

    record ValueRemove<K extends StructuredKey, V>(KVCommand.Remove<K> cause, Option<V> value) implements KVStoreNotification<K> {
        @Override
        public String toString() {
            return "ValueRemove[key=" + cause.key() + "]";
        }
    }
}
