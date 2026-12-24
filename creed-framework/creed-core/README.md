# creed-core

Shared library with no auto-configured beans. Today it holds one thing: **module defaults** —
`ModuleYamlEnvironmentPostProcessor` loads `META-INF/creed/<module>.yml` from every jar on the classpath, so a library
module brings its own defaults with the dependency alone.

```xml
<dependency>
    <groupId>com.creed</groupId>
    <artifactId>creed-core</artifactId>
</dependency>
```

The application that should read the files must have `creed-core` on its classpath (directly or through a library).
No module ships a `META-INF/creed/*.yml` yet.

## Why not an `application.yml` in the library

Only the first `application.yml` on the classpath is read, silently. A library that ships one either shadows the
application's own file or is shadowed by it. `META-INF/creed/<module>.yml` gives every module its own file name.

## How it works

1. **Registration** — `META-INF/spring.factories`, key `org.springframework.boot.EnvironmentPostProcessor` (Boot 4's
   package). Post-processors run before the context exists, so `AutoConfiguration.imports` cannot register them.
2. **When** — `SpringApplication.prepareEnvironment()` publishes `ApplicationEnvironmentPreparedEvent`;
   `EnvironmentPostProcessorApplicationListener` calls every post-processor by `getOrder()`:

   | Post-processor | Order | Does |
   |---|---|---|
   | `ConfigDataEnvironmentPostProcessor` | `HIGHEST_PRECEDENCE + 10` | `application*.yml`, profiles, **every `spring.config.import`** (`optional:`, `configserver:`, nested imports) |
   | `ModuleYamlEnvironmentPostProcessor` | `LOWEST_PRECEDENCE` | `classpath*:META-INF/creed/*.yml` |

   So it runs **after** `spring.config.import` has been fully resolved, and its sources rank **below** what the
   import brought in.
3. **Load** — `PathMatchingResourcePatternResolver` finds the files, `YamlPropertySourceLoader` turns each document into
   a `PropertySource` named `creed module defaults: <url>`, and each is `addLast`-ed. A multi-document file is added in
   reverse so its later document wins, as in `application.yml`.
4. **Reject** — any `spring.config.*` or `spring.profiles.*` key fails the startup (see Landmines).

`LoggingApplicationListener` initialises logging after the post-processors, so `logging.*` in a module file works.

Resulting order (an application with an import, a `@PropertySource` and `setDefaultProperties`, as printed by
`environment.getPropertySources()`):

```
configurationProperties
commandLineArgs                         (when there are arguments)
systemProperties
systemEnvironment
random
Config resource '…imp.yml'              ← spring.config.import
Config resource '…application.yml'
creed module defaults: …/m.yml          ← this library
applicationInfo
class path resource [ps.properties]     ← @PropertySource
defaultProperties                       ← SpringApplication.setDefaultProperties
```

## Same key in two places: which wins

Verified 2026-12-24 against Boot 4.2 with a real `SpringApplication` over jars built per case
(`ModuleYamlEnvironmentPostProcessorTest` pins the first five rows).

| Duplicate | Winner | Why |
|---|---|---|
| module yml vs `application.yml` / `.properties` | **application** | config data is added first, the module after it with `addLast` |
| module yml vs `application-<profile>.yml` | **profile file** | same |
| module yml vs command-line argument, system property, environment variable | **argument / property / variable** | those sources sit above all config data |
| two documents (`---`) in one module yml | **the later document** | documents added in reverse |
| module yml vs a file from `spring.config.import` (incl. config server) | **imported file** | the import is config data, resolved before this post-processor runs |
| module yml vs `SpringApplication.setDefaultProperties` | **module yml** | Boot moves `defaultProperties` back to the end after the post-processors |
| module yml vs `@PropertySource` on a `@Configuration` | **module yml** (!) | `@PropertySource` is added while configuration classes are parsed — later, also with `addLast`. An app that wants to override a module default must use its `application*.yml`, not `@PropertySource` |
| same key in two modules' files (different jars) | **the jar earlier on the classpath** | resources come in classpath order, each `addLast`-ed. With Maven that is dependency order (nearest / first declared) — unstable, so prefix keys with the module's name |
| same file name (`META-INF/creed/order.yml`) in two jars | **the jar earlier on the classpath** | `classpath*:` loads both; it does not shadow like `application.yml` |
| two files in one jar or directory (`x.yml`, `y.yml`) | **alphabetically first** (`x.yml`) | the resolver returns them sorted by name; don't rely on it — one file per module |
| placeholder `${foo}` in a module yml | resolved against the **whole** environment | so `foo` from `application.yml` wins over `foo` in the module file |
| list (`l: [1,2,3]` in module, `l: [9]` in app) | **`[9]`** — replaced, not merged | Boot binds an indexed list from the highest source that has any element |
| map (`mp: {a: 1, b: 2}` in module, `mp: {b: 3}` in app) | **`{a: 1, b: 3}`** — merged per key | map keys are bound per property |

## Landmines

- **Must run after `ConfigDataEnvironmentPostProcessor`** (`LOWEST_PRECEDENCE`): both use `addLast`, so running first
  would put module defaults above `application.yml`.
- **The files bypass Boot's config-data pipeline**: `on-profile`, `spring.config.import` and `<module>-dev.yml`
  variants do not work. A `-dev.yml` file there loads in every profile, as one more module; the first two are rejected
  at startup (an `on-profile` document would otherwise apply to every profile).
- **Keys read *during* config-data loading cannot come from here** — `spring.cloud.config.uri` / credentials,
  placeholders inside an import location: the config server was already called. Only `spring.config.*` and
  `spring.profiles.*` are rejected; the others are silently ignored.
