package io.hiki.core.lang

/**
 * The syntax tree. Nodes are compared by identity (the checker keys its results by node), so they are plain classes.
 * Every node knows its source [range]; names know their own range too, for diagnostics and the reference index (D12).
 */
sealed class Node(val range: SourceRange) {
    /** Height of the subtree, set by the parser (chains of `.` and `+` nest without brackets; D3.6 bounds it). */
    internal var height: Int = 1
}

class NumberLiteral(range: SourceRange, val value: Double, val text: String) : Node(range)
class TextLiteral(range: SourceRange, val value: String) : Node(range)
class BooleanLiteral(range: SourceRange, val value: Boolean) : Node(range)
class NullLiteral(range: SourceRange) : Node(range)
class ThisNode(range: SourceRange) : Node(range)
class ItNode(range: SourceRange) : Node(range)

/** A bare name: a binding, a predefined value, an element's property (shorthand for `it.name`), a type or a lambda's element. */
class NameNode(range: SourceRange, val name: String) : Node(range)

/** `target.name` */
class MemberNode(range: SourceRange, val target: Node, val name: String, val nameRange: SourceRange) : Node(range)

/** `target.name(arguments)` */
class MethodNode(range: SourceRange, val target: Node, val name: String, val nameRange: SourceRange, val arguments: List<Node>) : Node(range)

/** `name(arguments)` */
class CallNode(range: SourceRange, val name: String, val nameRange: SourceRange, val arguments: List<Node>) : Node(range)

/** `parameter -> body`, only as an argument of a method on a list of pages. */
class LambdaNode(range: SourceRange, val parameter: String, val parameterRange: SourceRange, val body: Node) : Node(range)

enum class UnaryOperator { Negate, Not }

class UnaryNode(range: SourceRange, val operator: UnaryOperator, val operand: Node) : Node(range)

enum class BinaryOperator { Or, And, Eq, Ne, Lt, Le, Gt, Ge, In, NotIn, Elvis, Plus, Minus, Times, Divide }

class BinaryNode(range: SourceRange, val operator: BinaryOperator, val left: Node, val right: Node, val operatorRange: SourceRange) : Node(range)

class IfNode(range: SourceRange, val condition: Node, val whenTrue: Node, val whenFalse: Node) : Node(range)

class Binding(val range: SourceRange, val name: String, val nameRange: SourceRange, val value: Node)

/** `{ bindings; body }`: its value is its last line. */
class BlockNode(range: SourceRange, val bindings: List<Binding>, val body: Node) : Node(range)

/** A whole formula: bindings, then the value. [hasComments]: the source contains a comment (D2: a query with one is text-only). */
class Program(val bindings: List<Binding>, val body: Node, val hasComments: Boolean, val source: String)

/** Walks [node] and its descendants, parents first. */
fun Node.walk(visit: (Node) -> Unit) {
    visit(this)
    when (this) {
        is MemberNode -> target.walk(visit)
        is MethodNode -> { target.walk(visit); arguments.forEach { it.walk(visit) } }
        is CallNode -> arguments.forEach { it.walk(visit) }
        is LambdaNode -> body.walk(visit)
        is UnaryNode -> operand.walk(visit)
        is BinaryNode -> { left.walk(visit); right.walk(visit) }
        is IfNode -> { condition.walk(visit); whenTrue.walk(visit); whenFalse.walk(visit) }
        is BlockNode -> { bindings.forEach { it.value.walk(visit) }; body.walk(visit) }
        else -> Unit
    }
}
