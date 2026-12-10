package io.github.aspen_ddp.amoebagraph_tinkerpop.conformance;

import io.github.aspen_ddp.amoebagraph_tinkerpop.AmoebaTinkerGraph;
import org.apache.tinkerpop.gremlin.GraphProviderClass;
import org.apache.tinkerpop.gremlin.structure.StructureStandardSuite;
import org.junit.runner.RunWith;

/** TinkerPop's structure suite against the provider. Opt-outs are on AmoebaTinkerGraph and in docs/Design.md */
@RunWith(StructureStandardSuite.class)
@GraphProviderClass(provider = AmoebaGraphProvider.class, graph = AmoebaTinkerGraph.class)
public class AmoebaStructureStandardTest {
}
