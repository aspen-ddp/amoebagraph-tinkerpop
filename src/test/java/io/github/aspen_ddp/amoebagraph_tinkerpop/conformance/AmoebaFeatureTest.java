package io.github.aspen_ddp.amoebagraph_tinkerpop.conformance;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Stage;
import io.cucumber.guice.CucumberModules;
import io.cucumber.junit.Cucumber;
import io.cucumber.junit.CucumberOptions;
import org.apache.tinkerpop.gremlin.features.AbstractGuiceFactory;
import org.apache.tinkerpop.gremlin.features.World;
import org.junit.runner.RunWith;

/** TinkerPop's process feature tests (gremlin-test's Gherkin features) against the provider, modelled on TinkerGraph's
  * TinkerGraphFeatureTest. The tags leave out the features declared off; skipped scenarios are in AmoebaWorld, and
  * both are in docs/Design.md, "Conformance" */
@RunWith(Cucumber.class)
@CucumberOptions(
        tags = "not @RemoteOnly and not @GraphComputerOnly and not @MultiProperties and not @MetaProperties and " +
               "not @AllowNullPropertyValues and not @UserSuppliedVertexPropertyIds and " +
               "not @TinkerServiceRegistry",
        glue = { "org.apache.tinkerpop.gremlin.features" },
        objectFactory = AmoebaFeatureTest.AmoebaGuiceFactory.class,
        features = { "classpath:/org/apache/tinkerpop/gremlin/test/features" },
        plugin = { "progress", "junit:target/cucumber.xml" })
public class AmoebaFeatureTest {

    public static final class WorldModule extends AbstractModule {
        @Override
        protected void configure() {
            bind(World.class).to(AmoebaWorld.class);
        }
    }

    public static final class AmoebaGuiceFactory extends AbstractGuiceFactory {
        public AmoebaGuiceFactory() {
            super(Guice.createInjector(Stage.PRODUCTION, CucumberModules.createScenarioModule(), new WorldModule()));
        }
    }
}
