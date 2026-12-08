package dev.pi.postbox.server

/** Configuration writes and notification-ledger reconciliation form one atomic decision. */
internal object ServerConfigurationLock { val lock = Any() }
