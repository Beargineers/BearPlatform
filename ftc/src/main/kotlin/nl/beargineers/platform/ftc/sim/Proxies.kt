package nl.beargineers.platform.ftc.sim

import java.lang.reflect.Proxy

/** What a [fake]'s answer returns for a method it doesn't handle */
internal object Unanswered

/**
 * An SDK device interface implemented by [answer]: the simulator's devices, and the tests'. Methods it leaves
 * [Unanswered] return zero, false or null, so a device only has to handle what the platform uses.
 */
internal inline fun <reified T> fake(crossinline answer: (method: String, args: List<Any?>) -> Any?): T =
    fakeOf(T::class.java) { method, args -> answer(method, args) }

/** Like [fake], implementing all of [interfaces]; it is cast to the first */
@Suppress("UNCHECKED_CAST")
internal fun <T> fakeOf(vararg interfaces: Class<*>, answer: (method: String, args: List<Any?>) -> Any?): T =
    Proxy.newProxyInstance(interfaces[0].classLoader, arrayOf(*interfaces)) { proxy, method, args ->
        val arguments = args?.asList().orEmpty()
        when (method.name) {
            "equals" -> return@newProxyInstance proxy === arguments[0]
            "hashCode" -> return@newProxyInstance System.identityHashCode(proxy)
            "toString" -> return@newProxyInstance "fake ${interfaces[0].simpleName}"
        }
        val result = answer(method.name, arguments)
        when {
            method.returnType == Void.TYPE -> null
            result !== Unanswered -> result
            method.returnType == java.lang.Boolean.TYPE -> false
            method.returnType == Integer.TYPE -> 0
            method.returnType == java.lang.Long.TYPE -> 0L
            method.returnType == java.lang.Double.TYPE -> 0.0
            method.returnType == java.lang.Float.TYPE -> 0f
            else -> null
        }
    } as T
