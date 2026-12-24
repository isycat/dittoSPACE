package space.ditto.server.core.profile

import space.ditto.server.core.auth.Member

/** Why a handle was refused, in words for the person who asked for it. */
class HandleException(override val message: String) : RuntimeException(message)

/** Gives a member another handle. The handle is the member's id, so what refers to it has to move along. */
fun interface HandleChanger {
    /** Returns [member] with [handle] as id, or throws [HandleException]. */
    suspend fun change(member: Member, handle: String): Member
}
