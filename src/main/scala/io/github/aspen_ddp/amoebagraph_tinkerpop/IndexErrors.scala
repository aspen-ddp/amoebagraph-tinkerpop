package io.github.aspen_ddp.amoebagraph_tinkerpop

import io.github.aspen_ddp.amoebagraph.error.{IndexedValueTooLarge, UniqueValueInUse}
import org.apache.tinkerpop.gremlin.structure.util.TransactionException

/** A commit refused because a value of a unique index is held by another vertex or edge (docs/Design.md, "Property indexes").
  * AmoebaGraph's error names the index's label and key, not the element kind
  */
final class UniqueConstraintViolation(val label: String, val key: String, cause: UniqueValueInUse)
  extends TransactionException(cause.getMessage, cause)

/** A commit refused because a value of an indexed key is over the database's indexed value limit: the index was
  * declared after the value was set
  */
final class IndexedValueRefused(val label: String, val key: String, cause: IndexedValueTooLarge)
  extends TransactionException(cause.getMessage, cause)
