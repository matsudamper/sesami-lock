package net.matsudamper.sesamilock.sesame.core.model

public enum class LockIntent(public val expectedStates: Set<MechanicalState>) {
    LOCK(expectedStates = setOf(MechanicalState.LOCKED)),
    UNLOCK(expectedStates = setOf(MechanicalState.UNLOCKED_VERIFIED, MechanicalState.OUT_OF_LOCK_RANGE)),
}
