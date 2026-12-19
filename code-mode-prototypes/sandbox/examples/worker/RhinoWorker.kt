package com.embabel.agent.codemode.prototype.sandbox.worker

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.UTFDataFormatException
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.Context
import org.mozilla.javascript.NativeJSON
import org.mozilla.javascript.RhinoException
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined
import org.mozilla.javascript.json.JsonParser

/** Child entry point. Only JSON and operation names cross the process boundary. */
internal object RhinoWorker {
    private val input = DataInputStream(System.`in`)
    private val output = DataOutputStream(System.out)

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            val source = input.readUTF()
            val arguments = input.readUTF()
            output.writeUTF("R" + execute(source, arguments))
        } catch (failure: RhinoException) {
            output.writeUTF("EJavaScript failure at line ${failure.lineNumber()}")
        } catch (tooLarge: UTFDataFormatException) {
            output.writeUTF("EMessage exceeds frame limit")
        } catch (failure: Exception) {
            output.writeUTF("EInvalid entry point or JSON")
        }
        output.flush()
    }

    private fun execute(source: String, arguments: String): String = Context.enter().use { context ->
        context.languageVersion = Context.VERSION_ES6
        context.optimizationLevel = -1
        context.maximumInterpreterStackDepth = 512
        context.setClassShutter { false }
        val scope = context.initSafeStandardObjects()
        val parser = JsonParser(context, scope)
        val host = context.newObject(scope)
        val bridge = object : BaseFunction(scope, ScriptableObject.getFunctionPrototype(scope)) {
            override fun call(cx: Context, scope: Scriptable, self: Scriptable?, args: Array<out Any?>): Any? {
                require(args.size == 2 && args[0] is CharSequence)
                val operation = args[0].toString()
                require(operation.length in 1..256)
                // A writeUTF frame is bounded to 65,535 bytes. Write the variable-size part first.
                output.writeUTF("C" + NativeJSON.stringify(cx, scope, args[1], null, null))
                output.writeUTF(operation)
                output.flush()
                return parser.parseValue(input.readUTF())
            }
        }
        ScriptableObject.putProperty(host, "call", bridge)
        context.evaluateString(scope, source, "program", 1, null)
        val entry = scope.get("main", scope) as org.mozilla.javascript.Function
        val result = entry.call(context, scope, scope, arrayOf(parser.parseValue(arguments), host))
        if (Undefined.isUndefined(result)) "null" else NativeJSON.stringify(context, scope, result, null, null).toString()
    }
}
