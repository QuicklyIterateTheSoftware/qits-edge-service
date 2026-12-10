package eu.wohlben.qits.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/**
 * The edge's configuration resolved the way the NATIVE image resolves it (qits-3259 T4.2): this
 * module's {@code application.properties} (prod profile) as "Runtime Values" at ordinal 0, and the
 * deployer's variables as the environment at 300. A {@code @QuarkusTest} cannot show that.
 */
class NativeConfigResolutionTest {

  /** The public edge: no variant, no token. */
  static final Map<String, String> PUBLIC_EDGE =
      Map.of("QITS_ENVIRONMENT", "dev", "QITS_DOMAIN", "wohlben.eu");

  @Test
  void thePublicEdgeKeepsThePropertiesInTheNativeImage() throws Exception {
    SmallRyeConfig config = config(runtimeValues(), PUBLIC_EDGE);
    assertEquals("false", config.getRawValue("qits.edge.public.enabled"));
    assertEquals("9m30s", config.getRawValue("quarkus.shutdown.timeout"));
    assertEquals("8080", config.getRawValue("quarkus.http.port"));
  }

  @Test
  void theMappingsStartWithUnknownKeysRefused() throws Exception {
    // qits-3261: the tunnel DNS, WireGuard, ACME and variant keys are gone. A properties line left
    // for one of them fails here. Old settings a container may still carry must break nothing.
    Map<String, String> env = new HashMap<>(PUBLIC_EDGE);
    env.put("QITS_EDGE_DNS_NODE_ADDRESS", "46.224.171.33");
    env.put("QITS_VARIANT", "private");
    SmallRyeConfig config = mapped(runtimeValues(), env);
    assertEquals("wohlben.eu", config.getConfigMapping(EdgeConfig.class).domain());
    for (var source : config.getConfigSources()) {
      if (source instanceof EnvConfigSource) {
        continue;
      }
      for (String key : source.getPropertyNames()) {
        for (String retired :
            List.of(
                "qits.edge.dns.",
                "qits.edge.wireguard.",
                "qits.edge.acme.",
                "qits.edge.exposure",
                "qits.edge.telemetry.",
                "qits.edge.peer-log.")) {
          assertFalse(key.startsWith(retired), key + " in " + source.getName());
        }
      }
    }
  }

  /** The configuration as the native image has it: the file at 0, the environment at 300. */
  static SmallRyeConfig config(Map<String, String> file, Map<String, String> env) {
    return new SmallRyeConfigBuilder()
        .addDefaultInterceptors()
        .withSources(new PropertiesConfigSource(file, "Runtime Values", 0))
        .withSources(new EnvConfigSource(env, 300))
        .build();
  }

  /** {@link #config} with every {@code qits.edge} mapping of this module, unknown keys refused. */
  static SmallRyeConfig mapped(Map<String, String> file, Map<String, String> env) {
    return new SmallRyeConfigBuilder()
        .addDefaultInterceptors()
        .withMapping(EdgeConfig.class)
        .withMapping(AuthConfig.class)
        .withMapping(SessionsConfig.class)
        .withMapping(IdpConfig.class)
        .withValidateUnknown(true)
        .withConverter(
            java.time.Duration.class, 200, new io.quarkus.runtime.configuration.DurationConverter())
        .withSources(new PropertiesConfigSource(file, "Runtime Values", 0))
        .withSources(new EnvConfigSource(env, 300))
        .build();
  }

  /** This module's application.properties as the prod build records it. */
  static Map<String, String> runtimeValues() throws Exception {
    Properties file = new Properties();
    try (Reader reader =
        Files.newBufferedReader(Path.of("src/main/resources/application.properties"))) {
      file.load(reader);
    }
    Map<String, String> values = new HashMap<>();
    for (String key : file.stringPropertyNames()) {
      if (!key.startsWith("%")) {
        values.putIfAbsent(key, file.getProperty(key));
      }
    }
    for (String key : file.stringPropertyNames()) {
      if (key.startsWith("%prod.")) {
        values.put(key.substring("%prod.".length()), file.getProperty(key));
      }
    }
    return values;
  }
}
