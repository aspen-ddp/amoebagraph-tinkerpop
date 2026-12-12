package io.github.aspen_ddp.amoebagraph_tinkerpop.conformance;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Stage;
import io.cucumber.guice.CucumberModules;
import io.cucumber.junit.Cucumber;
import io.cucumber.junit.CucumberOptions;
import org.apache.tinkerpop.gremlin.features.AbstractGuiceFactory;
import org.apache.tinkerpop.gremlin.features.World;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.runner.RunWith;

/** AmoebaFeatureTest's scenarios, tags and skips again, over graphs with property indexes declared on what they hold
  * (AmoebaIndexedWorld): no result may depend on whether an index exists. Afterwards it asserts that index lookups
  * ran, so it cannot pass without using them.
  * Opt-in until the upstream catalog-read and stuck-transaction bugs are fixed:
  * {@code AMOEBA_INDEXED_FEATURES=1 sbt 'testOnly *AmoebaIndexedFeatureTest'} */
@RunWith(Cucumber.class)
@CucumberOptions(
        tags = "not @RemoteOnly and not @GraphComputerOnly and not @MultiProperties and not @MetaProperties and " +
               "not @AllowNullPropertyValues and not @UserSuppliedVertexPropertyIds and " +
               "not @TinkerServiceRegistry",
        glue = { "org.apache.tinkerpop.gremlin.features" },
        objectFactory = AmoebaIndexedFeatureTest.AmoebaIndexedGuiceFactory.class,
        features = { "classpath:/org/apache/tinkerpop/gremlin/test/features" },
        plugin = { "progress", "junit:target/cucumber-indexed.xml" })
public class AmoebaIndexedFeatureTest {

    // Set once the class runs: JUnit runs @AfterClass even when @BeforeClass skipped the class
    private static volatile boolean running = false;

    @BeforeClass
    public static void startCounting() {
        String enabled = System.getenv("AMOEBA_INDEXED_FEATURES");
        Assume.assumeTrue("Opt-in: set AMOEBA_INDEXED_FEATURES to run", enabled != null && !enabled.isEmpty());
        running = true;
        AmoebaIndexedWorld.startCounting();
    }

    @AfterClass
    public static void indexesWereUsed() {
        if (running) {
            AmoebaIndexedWorld.assertIndexesUsed();
        }
    }

    public static final class WorldModule extends AbstractModule {
        @Override
        protected void configure() {
            bind(World.class).to(AmoebaIndexedWorld.class);
        }
    }

    public static final class AmoebaIndexedGuiceFactory extends AbstractGuiceFactory {
        public AmoebaIndexedGuiceFactory() {
            super(Guice.createInjector(Stage.PRODUCTION, CucumberModules.createScenarioModule(), new WorldModule()));
        }
    }
}
