package io.github.asancart.android.core.profile

/** Why a Profile can't be turned on yet (REQ-APP-027). */
enum class ActivationBlocker {
    /** The Profile has no Card Binding. */
    NO_CARD_BINDING,

    /** Receive SMS or read SMS is not granted (REQ-APP-026). */
    SMS_PERMISSION_MISSING,

    /** A Profile that is on binds the same SMS and shares no card number ([BindingRules.conflict], REQ-APP-006). */
    NO_SHARED_CARD,
}

/**
 * REQ-APP-027: turning a Profile on is blocked, with the reasons shown, until it has at least one
 * Card Binding, both SMS permissions are granted, and it can be told apart from the Profiles that are
 * on ([profiles]: all of them). Empty means the switch can be turned on.
 */
fun Profile.activationBlockers(smsPermissionsGranted: Boolean, profiles: List<Profile>): Set<ActivationBlocker> = buildSet {
    if (cardBindings.isEmpty()) add(ActivationBlocker.NO_CARD_BINDING)
    if (!smsPermissionsGranted) add(ActivationBlocker.SMS_PERMISSION_MISSING)
    if (BindingRules.conflict(this@activationBlockers, profiles.filter { it.enabled }) != null) add(ActivationBlocker.NO_SHARED_CARD)
}
