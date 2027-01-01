# JAX-RS Requests Logging

[![Quality Gate](https://github.com/chavaillaz/jaxrs-logging/actions/workflows/code-quality.yml/badge.svg)](https://github.com/chavaillaz/jaxrs-logging/actions/workflows/code-quality.yml)
[![Dependency Check](https://github.com/chavaillaz/jaxrs-logging/actions/workflows/dependency-check.yml/badge.svg)](https://github.com/chavaillaz/jaxrs-logging/actions/workflows/dependency-check.yml)
[![Maven Central](https://img.shields.io/maven-central/v/com.chavaillaz/jaxrs-logging)](https://central.sonatype.com/artifact/com.chavaillaz/jaxrs-logging)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)

This library allows you to easily log (with MDC) requests and responses by annotation of JAX-RS resources.

## Installation

The dependency is available in maven central (see badge for version):

```xml
<dependency>
    <groupId>com.chavaillaz</groupId>
    <artifactId>jaxrs-logging</artifactId>
</dependency>
```

It requires Java 21 or later, and the Jakarta RESTful Web Services API 3.1 or later, which the application
server or JAX-RS implementation of the application provides: built against 4.0, it calls nothing 4.0 added.

The jar is a named module, `com.chavaillaz.jakarta.rs`, exporting the following packages:

| Package                             | Content                                                                    |
|-------------------------------------|----------------------------------------------------------------------------|
| `com.chavaillaz.jakarta.rs`         | Annotations activating and configuring the logging, and the feature        |
| `com.chavaillaz.jakarta.rs.client`  | Logging of the calls made through a JAX-RS client                          |
| `com.chavaillaz.jakarta.rs.filter`  | Filters keeping values out of the bodies logged                            |
| `com.chavaillaz.jakarta.rs.capture` | How the bodies logged are captured                                         |
| `com.chavaillaz.jakarta.rs.mdc`     | Propagation of MDC to the threads a task is handed to                      |

On the module path, export the package of the body filter classes your resources name to this module, which
instantiates them by reflection.

The API is annotated with [JSpecify](https://jspecify.dev): every package is `@NullMarked`, meaning every
parameter, return value and field is non-null unless explicitly marked `@Nullable`, so static analysis tools
(IDE inspections, NullAway, the Checker Framework, ...) can catch null-safety issues in your code at build time.

### Snapshots

Every push to `master` passing the code quality checks publishes its snapshot, under the version of its POM, to
[GitHub Packages](https://github.com/chavaillaz/jaxrs-logging/packages), for an application to try a change before
its release. Maven downloads the latest build of that version once it looks for a newer one: once a day, or at every
build run with `-U`. GitHub asks for a token to download from it, even for a public package: a personal access token
(classic) with the `read:packages` scope, which goes in the settings of Maven (`~/.m2/settings.xml`) under the
identifier of the repository the application declares:

```xml
<repository>
    <id>github-jaxrs-logging</id>
    <url>https://maven.pkg.github.com/chavaillaz/jaxrs-logging</url>
    <releases>
        <enabled>false</enabled>
    </releases>
</repository>
```

```xml
<server>
    <id>github-jaxrs-logging</id>
    <username>YOUR_GITHUB_USERNAME</username>
    <password>YOUR_TOKEN</password>
</server>
```

## Compatibility

A runtime scanning the application for providers discovers `LoggedFeature`; any other has the application
register it. The library runs on these, smoke-tested with the same resources on each:

| Runtime         | JAX-RS implementation                     | `LoggedFeature`                                      |
|-----------------|-------------------------------------------|------------------------------------------------------|
| WildFly 41      | RESTEasy 7 (Jakarta REST 4.0)             | Discovered                                           |
| Open Liberty 26 | RESTEasy, `restfulWS-4.0`                 | Discovered                                           |
| Payara 7        | Jersey 4 (Jakarta REST 4.0)               | Discovered                                           |
| Quarkus 3.39    | Quarkus REST or RESTEasy Classic (3.1)    | Discovered, through the index the jar carries        |
| Spring Boot 4.1 | Jersey 4, `spring-boot-starter-jersey`    | Registered in the `ResourceConfig`                   |
| Helidon MP 4.5  | Jersey 3.1                                | Returned by `Application.getClasses()`               |
| Apache CXF 4.2  | CXF (Jakarta REST 4.0)                    | Given to the `JAXRSServerFactoryBean`                |

Quarkus and CXF answer an exception no `ExceptionMapper` handles outside of JAX-RS, so the request failing with
it is not logged as `Processed ...`, nor as `Received ...` if its method reads the body itself, which an
`ExceptionMapper<Throwable>` of the application avoids. Jersey logs such a request as a `500`, but the server itself
answers it, without the request identifier: the same mapper gets it returned. Jersey also serves a `HEAD` request as a
`GET` one, which is how it is logged. CXF builds the sub-resource a locator returns when it is first requested, out of
reach of `LoggedFeature`, a JAX-RS dynamic feature, unless it resolves it statically from the class the locator
declares it returns: `setStaticSubresourceResolution(true)` on the `JAXRSServerFactoryBean`, or
`jaxrs.static.subresources` set to `true` for its servlet.

Quarkus REST shows the library nothing of a response streamed from a `Multi` or through a `SseEventSink`: such
a request is not logged as `Processed ...`, and its identifier is not returned. CXF describes the response of a
resource method taking a `SseEventSink` before it runs that method, so its request is logged with the status
`200`, whatever the method answers.

Quarkus REST sends a file by itself, ranges included, as long as no writer interceptor applies to the resource
method, and `LoggedFeature` needs one to log how writing the response ended. A logged method thus answers a
range request for a `File` or a `Path` with the whole of it, any request for a Vert.x `AsyncFile` with a `500`,
and sends a string, a byte array or a buffer of 8 KB or more without its `Content-Length`. Leave the methods
sending files without an annotation of this library, their class included: one there has all of its methods
logged.

Micronaut is not supported: its JAX-RS module is no JAX-RS implementation, and neither discovers the providers
of a library nor runs the writer interceptors completing the requests answered with an entity.

## Usage

The logging of requests and responses is done by `LoggedFeature`, activated on a resource with:

```java
@Logged
```

or any other annotation of this library configuring it, `@LoggedBody` and `@LoggedMapping` (see below).

It will add the following information to MDC for the request processing
(meaning that all logs within the processing of the request by the resource will have them):

* Request identifier (from the X-Request-ID header by default, or a random UUID)
* Request HTTP method
* Request URI path relative to the base URI
* Request query parameters
* Resource class matched by the current request
* Resource method matched by the current request

Once the response is computed, the request will be logged using the format:

```
Processed [method] [URI] with status [status] in [duration]ms
```

with the following MDC fields set:

* Response HTTP status, as the response filters of the application leave it - except for a response without an
  entity, or to a `HEAD` request, which is logged ahead of the filters with a priority below
  `Priorities.HEADER_DECORATOR`: one of them failing would cost the request its line otherwise. A filter changing
  the status of such a response needs a higher priority, as the default one is
* Response duration in milliseconds, covering the whole request from the first JAX-RS filter on: authenticating
  the caller in one counts, and so does serializing and writing the response entity (a response whose body takes
  200ms to render is reported as such, not as the handful of milliseconds preceding it)

That line is written at a level derived from the status: `ERROR` for a server error (5xx), `WARN` for a
client error (4xx), `INFO` otherwise. Client errors are deliberately not errors - a `404` or a `400` is
the application working as designed and says something about the caller, not about the service - but a
failed request logged at the same level as a successful one is a line nobody is alerted on, and the
library is the one place that already knows which it was. Set `responseLevel` in the
[configuration](#configuration) to fit your own conventions.

Only the requests matched to a resource method are logged, and returned their identifier. One answered before that,
with a `404`, `405`, `406` or `415` of the runtime or by a `@PreMatching` filter, has neither, whatever class its path
belongs to.

A response that fails to be written - an entity that cannot be serialized, a stream failing or a client leaving
halfway - is logged as a `500` whatever the resource method answered, in MDC and for the level too, with the
class and message of the exception, which no [body filter](#body-filters) rewrites:

```
Processed [method] [URI] with status 500 in [duration]ms, writing the response failed: [exception]
```

A `WebApplicationException` is logged with the status it carries instead. What the client got depends on when
the failure occurred: an error response, to which an `ExceptionMapper` may have given another status, or a
response cut short once part of it was sent. A client that left cannot be told from an entity that cannot be
serialized, which Jackson 2 reports with an `IOException` too: both get the level `responseLevel` gives a `500`.

A response sent part by part - a Jersey `ChunkedOutput`, the events of a resource method taking a
`SseEventSink` - is logged with its first part, whereas a `StreamingOutput` is covered to its end. The line
tells so for such a method, which keeps the MDC entries of its request, except the status, the duration and the
bodies, for whatever it logs from then on:

```
Processed [method] [URI] with status [status] in [duration]ms, later events not included
```

What fails once the request is logged does not show: a server-sent event, a part of a Jersey `ChunkedOutput`,
the range of a file on RESTEasy, or the entity of a `HEAD` request. Nor does a client that left, when the
runtime does not report it: none does for a response that fits in its buffers, and Quarkus does not always
for a larger one.

Everything the library logs goes through two loggers, named after its features:
`com.chavaillaz.jakarta.rs.LoggedFeature` for the requests received, and
`com.chavaillaz.jakarta.rs.client.LoggedClientFeature` for the calls made (see [Client calls](#client-calls)),
the failures to log them included - a body filter that threw, an annotation that cannot be read.

Note that setting the logger of `LoggedFeature` above `INFO` disables body capture entirely (see below), so
failures are then logged at `WARN`/`ERROR` but without their bodies: whether a request failed is only known
once it has been answered, long after the decision to capture its body had to be made.

The identifier the request was logged under is also returned to the caller as `X-Request-ID`. Without it,
that identifier only exists on the server: a caller reporting "your API returned a 500 at about 14:32"
leaves whoever picks up the report searching by timestamp, while a caller quoting the identifier from the
response points straight at the request. A header already set by the application (or by a gateway in front
of it) is left alone. Some runtimes answer an exception no `ExceptionMapper` handles without it (see
[Compatibility](#compatibility)). The [configuration](#configuration) reads and returns it in another header with
`requestIdHeader`, or stops returning it with `withoutReturnedRequestId()`.

A `Response` the application keeps to answer several requests, in a constant or a cache, returns each of them
its own identifier. Requests answered at the same moment share its headers, though, and the identifier it held
last is returned by a copy made of it (`Response.fromResponse`) and by a method that is not logged: build a
response per request where the callers rely on it.

Additional logging features can be activated with `@LoggedBody`, inside `@Logged` or in place of it:

```java
@Logged(@LoggedBody(value = {LOG, MDC}, filters = YourBodyFilter.class, limit = 10_000))
```

* **value**: Types of body logging to activate, none by default, which logs no body
    * `LOG`: Logging the body in a new log line (`Received [method] [URI] [body]` for the request,
      appended to `Processed ...` for the response)
    * `MDC`: Logging the body as MDC only, included in the `Processed ...` log line
* **filters**: Classes implementing the functional interface
  [LoggedBodyFilter](src/main/java/com/chavaillaz/jakarta/rs/filter/LoggedBodyFilter.java) to filter any body
  before writing it in logs, for example to remove sensitive data that could be present
  (see [Body filters](#body-filters) for the ready-made ones).
* **limit**: Size limit in bytes of the body logged, 64 KiB by default (`-1` for none).
* **directions**: Whether the configuration applies to the request, the response, or both (default).

By default, `@LoggedBody` applies to both the request and the response. Repeat the annotation with different
`directions` to configure them separately:

```java
@LoggedBody(value = MDC, directions = REQUEST)
@LoggedBody(value = LOG, directions = RESPONSE)
```

Several can also be given inside `@Logged`, as in `@Logged({@LoggedBody(...), @LoggedBody(...)})`, but not next to
it: the compiler wraps them in a `@Logged` of its own, and refuses a second one.

A configuration applying to a single direction wins over one applying to both, and among several as specific
as one another, the first one declared wins.

`@LoggedBody` and `@LoggedMapping` activate the logging too, as they configure it: a method declaring a single
`@LoggedBody(LOG)`, or several, has its requests logged, bodies included, without any `@Logged`.

A captured body is buffered in memory, which is why `limit` defaults to 64 KiB: enough for the payloads of most
APIs, while a large (or client-controlled) one costs no more than that, in memory and in the logs. A body cut
short by that limit ends with `...[truncated]`, so a partial payload is never mistaken for what the application
actually sent or received. `limit = -1` removes the limit, at the risk of performance or memory issues: a body
is then cut the same way where the heap has no room for more of it, and one too large to be rendered with the
memory left is left out of the logs: logging it fails neither way the request it only observes.

A body is captured while its entity is read or written. Some parameters leave the reading to the resource method,
an `InputStream`, a `Reader`, a `Source` or the `MappingIterator` of Jackson for example: such a request is logged
as received once it is answered, with its body as far as the method read it and, like any other, up to the `limit`.
An answer given while another thread runs the [filters](#body-filters) of that body waits for them, a second at most.

Only Jersey reads a form with its providers for `@FormParam` parameters. On the other runtimes, its body is not
logged unless the method takes the form as its entity, a `MultivaluedMap<String, String>` for example.

Whether a request has a body is decided from its headers, as some runtimes only know once they received it. A
request announcing none is logged as received at once, any other with its body once read, or without it once
answered when nothing read it. HTTP/2 also lets a client send a body no header announces: such a request is
logged as received twice, the second time with that body.

A body whose content type is not text-based (for example `application/octet-stream`, `application/pdf`,
`image/png` or a `multipart/*` type) is logged as a lowercase hexadecimal string instead of being decoded as
text, to avoid filling logs with replacement characters for binary payloads such as file uploads - unless it
has [filters](#body-filters), which could not read it: it is then left out. A text body is decoded with the
charset its content type declares (`text/plain; charset=ISO-8859-1`, for example), and as UTF-8 when it
declares none.

Nothing is captured at all when the logger is configured above `INFO`, so an application that turns this
logging off does not pay for buffering and filtering bodies it will never write.

Bodies are captured by an interceptor `LoggedFeature` registers on the resource methods logging one, after any
entity coder, so that what is logged is the entity itself rather than its transfer encoding - a
`Content-Encoding: gzip` request or response is logged as the payload, not as gzip noise.

## Example

Given an endpoint on which users can create new articles, annotated with `@Logged`
(the annotation can also be on methods, for example in case of specific configuration):

```java
@Path("/article")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Logged(@LoggedBody(MDC))
public class ArticleResource {

    @POST
    public Article create(Article article) {
        // Creation of the article in the database
    }

}
```

When the following request is sent:

```
POST service.company.com/article
Content-Type: application/json

{ "content": "Something" }
```

Then the following log is written:

```
Processed POST /article with status 200 in 15ms
```

with the following MDC fields:

* `request-id: 02625ee3-03ae-4e26-a83b-74477c5824d2`
* `request-method: POST`
* `request-uri: /article`
* `request-body: { "content": "Something" }`
* `resource-class: ArticleResource`
* `resource-method: create`
* `response-status: 200`
* `response-body: { "id" : 1, "content": "Something" }`
* `duration: 15`

## MDC Mappings

Mappings can be defined to create MDC entries applied to any logs during the request processing from:

* Any header of the request
* Any query parameter of the request
* Any path parameter of the request

Those mappings are defined with annotations to put on JAX-RS methods, classes and possibly their interfaces.

The example below defines three mappings and creates the following MDC entries:

* `request-user-agent` from the header `User-Agent`
* `request-topic` from the path parameter `topic`
* `request-draft` from the query parameter `draft`

```java
@POST
@Logged
@Path("/{topic}/article")
@LoggedMapping(type = HEADER, mdcKey = "request-user-agent", paramNames = "User-Agent")
@LoggedMapping(type = PATH, mdcKey = "request-topic", paramNames = "topic")
@LoggedMapping(type = QUERY, mdcKey = "request-draft", paramNames = "draft")
public Article create(@PathParam("topic") String topicId, @QueryParam("draft") Boolean draft, Article article) {
    // Creation of the article
}
```

Automatic mapping can also be enabled to create MDC entries with the same names as the parameters. It only
ever adds entries: a parameter named after an entry already taken - a field of the library, the key of an
explicit mapping, or an entry the application or another library put before - is left out. A prefix keeps the
names the client chooses apart from those of the entries the application puts later on:

```java
@LoggedMapping(type = HEADER, auto = true, mdcPrefix = "header-")
```

This automatic mapping creates, for example, the following MDC entries for a common HTTP request:

* `header-Accept` with value `*/*`
* `header-Accept-Encoding` with value `gzip,deflate`
* `header-Connection` with value `Keep-Alive`
* `header-Host` with value `localhost:8081`

Specific mappings can also be excluded (without giving `mdcKey` value):

```java
@LoggedMapping(type = HEADER, paramNames = "Accept")
```

The mappings declared on every declaration site of the resource method - itself, the methods it overrides,
the interfaces and superclasses of its class, the class itself - all apply, but a parameter is mapped once at
most: of the mappings naming it, the one declared closest to the resource method wins (see
[Annotation resolution](#annotation-resolution)), and among those declared at the same place, the first one,
whether they map the parameter or exclude it. Several mappings may share an MDC key: in the same order, the first
one whose parameter has a value in the request fills it, as a tenant read from the path, or else from a header. An
automatic mapping leaves out the parameters named by the mappings that apply.

Every MDC entry the library creates is removed once the request has been logged. When a request completes
on a different thread than the one that started it (a resumed `@Suspended` response, a reactive resource
method), the removal cannot reach the thread that set them, and a wrapper restoring the context map it saved
before the request completed puts them back, so the library also sweeps its own leftovers at the start of
every request, logged or not, before the runtime matches it to a resource method - mapped keys included,
whose names are only known once the client has sent the request. The same goes for a request failing with an
exception no `ExceptionMapper` handles, on a runtime answering it outside of JAX-RS (see
[Compatibility](#compatibility)), and for one whose resource method still sends events once it is logged. What
the runtime does not serve still finds them on the thread: a servlet filter running before it, or another
servlet.

Automatic mapping never copies a credential-carrying header (`Authorization`, `Cookie`, `X-Api-Key`, ...)
into MDC, as `auto = true` is a blanket "map whatever the client sent" instruction and is otherwise an easy
way to end up with bearer tokens and session cookies permanently stored in a log aggregator. Neither does it copy
a header giving a URL (`Referer`, `X-Original-URL`, ...), whose query may hold a credential as well. The names
recognized are in [CredentialNames](src/main/java/com/chavaillaz/jakarta/rs/internal/CredentialNames.java); extend or
restrict them with `sensitiveParameters` in the [configuration](#configuration). An explicit mapping naming a
header is a deliberate decision and is left alone.

## Credentials in query parameters

Query parameters are logged by default as `request-parameters`, with nothing to configure, so a caller
passing a credential in the query string puts it in the logs of every service it reaches. That is bad
practice and well known as such, and it is also what OAuth's implicit and authorization-code-in-URL flows,
presigned URLs and plenty of internal APIs do - the application has no say in what its callers send.

The value of a parameter whose name is a well-known credential name (`access_token`, `password`,
`client_secret`, the `X-Amz-Signature` of a presigned URL, ... see [CredentialNames](src/main/java/com/chavaillaz/jakarta/rs/internal/CredentialNames.java))
is therefore replaced with `***`, while the name stays visible - knowing a token was supplied at all is
the useful part for troubleshooting, and the name is not the secret:

```
request-parameters: access_token=***&topic=news
```

The parameters are logged decoded, with `%`, `&` and, in a name, `=` percent-encoded, so no value can pass for
a parameter of its own: `?q=a%26access_token%3Dforged` is logged as `q=a%26access_token=forged`. So is the
path, with white space, `%`, `?`, `#`, and a `/` or `;` inside a segment percent-encoded, so none can pass for the
rest of the line or for a query: `/files/a%3Fadmin=true` is logged as the caller sent it.

A name is recognized by its letters alone, and by what it ends with: `accessToken`, `access-token` and
`user[access_token]` are masked as well, and so is `partnerToken`, unlike `tokenType` or the tokens of a paged
list (`pageToken`, `continuation-token`, ...).

Automatic `QUERY` mapping skips those parameters entirely, the way it does for headers. Names too commonly
used for ordinary things to mask for everyone (`code`, for instance) are not recognized; add whatever your
callers actually send with `sensitiveParameters` in the [configuration](#configuration), composing with the
default names, or let through a harmless one ending like a credential:

```java
LoggedFeatureConfiguration.builder()
        .sensitiveParameters((type, name) -> (isCredential(type, name) && !"lockToken".equals(name))
                || (type == QUERY && "code".equals(name)))
        .build();
```

The path of a request is logged too, and the application names its parameters, not its callers: none is masked
unless you declare it. Its value is then masked wherever the path holds it, in the lines as in `request-uri`:

```java
LoggedFeatureConfiguration.builder()
        .sensitiveParameters((type, name) -> isCredential(type, name)
                || (type == PATH && "token".equals(name)))
        .build();
```

```
Processed POST /reset/*** with status 200 in 12ms
```

A value of up to three characters is only masked where it stands alone (`/patients/***/visits/11`), and a path
is masked as a whole (`/***`) when it does not hold the value as it is, or exceeds 2048 characters. A matrix
parameter (`/articles;jsessionid=...`) is masked when a query or a path parameter of its name would be, so the
well-known credential names are by default.

The same goes for the calls logged by [LoggedClientFeature](#client-calls), which log the URI of each call whole:
the value of the same query and matrix parameters is masked, and so is the user information a URI may embed,
which is either a credential or the name going with one:

```
Calling GET https://***@service.company.com/article?topic=news&access_token=***
```

The builder of the client feature takes a `sensitiveParameters` predicate as well, asked about the query and
matrix parameters of each call: give it the one of your server configuration, or one of its own for the
services your application calls, such as the key a partner API expects in its query string. The other parameters
of a path are logged as they are: a call holds its URI, not the template it was made from.

## Body filters

A body filter rewrites a captured body before it is logged, which is how a value that must never reach the
logs is kept out of them. Three ready-made ones cover the usual cases:

| Filter                                                                                               | Masks                                                                                    |
|------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------|
| [JsonMaskingBodyFilter](src/main/java/com/chavaillaz/jakarta/rs/filter/JsonMaskingBodyFilter.java)   | The value of the named JSON properties, at any depth, unless it is an object or an array |
| [FormMaskingBodyFilter](src/main/java/com/chavaillaz/jakarta/rs/filter/FormMaskingBodyFilter.java)   | The value of the named `application/x-www-form-urlencoded` parameters                    |
| [RegexMaskingBodyFilter](src/main/java/com/chavaillaz/jakarta/rs/filter/RegexMaskingBodyFilter.java) | Whatever a given regular expression captures, for any other format                       |

```
{"user":"jane","password":"hunter2"}   ->  {"user":"jane","password":"***"}
grant_type=password&password=hunter2   ->  grant_type=password&password=***
```

Names are matched exactly, case included: masking `password` leaves `Password` and `new_password` as they are.
Give them as the application knows them, whichever characters the body escapes in JSON or percent-encodes (as
UTF-8) in a form: `user[password]` also covers the `user%5Bpassword%5D` of a browser, and `contraseña` the
`contrase\u00f1a` of many a JSON library. A `password` holding a JSON object or array is left as it is as well: name
the properties inside the object, and mask the values of an array with a filter of your own.

`@LoggedBody(filters = ...)` takes classes, which must be instantiable without arguments, so configuring
one for a resource means declaring a subclass that fixes its arguments:

```java
public class CredentialsMask extends JsonMaskingBodyFilter {

    public CredentialsMask() {
        super("password", "token");
    }

}
```

```java
@Logged(@LoggedBody(value = MDC, filters = CredentialsMask.class))
```

`LoggedClientFeature.builder()` accepts instances as well, so no subclass is needed there:

```java
client.register(LoggedClientFeature.builder()
        .logRequestBody()
        .bodyFilters(new JsonMaskingBodyFilter("password", "token"))
        .build());
```

Filters run in the order they are declared, so one masking a value and another truncating it behave
predictably. They work on the captured text rather than on a parsed document on purpose: a body reaching a
filter may have been cut by `limit`, or be malformed - which is exactly when the logs matter most - and a
parser would reject both.

A filter reads text, and would find nothing to mask in the hexadecimal a body of any other content type is
logged as, although anybody decodes it back to that body. Such a body is therefore dropped when it has filters,
and logged as `[body dropped: its filters cannot read application/pdf, 5310 bytes]`. So is a body nothing says
the content type of: have the client send its `Content-Type`, and declare what the resource method `@Produces`,
for the filters to apply. A body in UTF-16 needs its charset there as well (`application/json; charset=UTF-16`):
it is read as UTF-8 otherwise, and dropped for the null characters this finds in it.

A filter of your own only has to implement `filter(StringBuilder)`, which is given a copy of the body. If it
has nothing to change in most bodies, also override `apply(CharSequence)` to return the body it is given as
it is in that case, as the ready-made filters do: that spares copying every body logged just to find there
was nothing to filter in it.

A filter that throws never reaches the application: the body is dropped and logged as
`[body dropped: a filter failed]`, and the failure is reported on the logger of the feature, with the class and
the stack trace of the exception and its causes but without their messages, which may quote the body. Dropping it
rather than falling back to the captured text is deliberate - a filter that threw has by definition not
finished redacting, so what it was working on is exactly what must not be written. The same goes for a
filter class that cannot be instantiated (a constructor or class that is not `public`, an inner class that
is not `static`, ...): the failure is reported once, and every body it was declared for is dropped rather
than logged unredacted.

More generally, nothing this library does while logging is allowed to fail a request, the callbacks of the
application included: capture, filtering and log writing all run inside a `finally` block, where a thrown
exception would otherwise replace the exception the exchange actually failed with (or turn a good response into
a 500). Only an error the JVM may not recover from goes through, such as an `OutOfMemoryError` of `mdcEntries`.

## Annotation resolution

`@Logged`, `@LoggedBody` and `@LoggedMapping` are looked up, for each resource method, at six declaration
sites, from the most to the least specific, any of them declared at any of these sites having its requests
logged:

1. the resource method itself
2. the methods it overrides on the superclasses of the resource class, an abstract base resource for instance
3. the methods it implements on the interfaces of the resource class
4. those interfaces themselves
5. the resource class itself
6. its superclasses

The first site declaring `@Logged` or `@LoggedBody` wins **entirely** - a more specific declaration replaces
a less specific one rather than being merged with it. This is what lets a method opt out of a class-level
configuration by redeclaring an empty one:

```java
@Logged(@LoggedBody(MDC))
public class ArticleResource {

    @POST
    public Article create(Article article) {
        // Inherits the class-level body logging
    }

    @POST
    @Path("/import")
    @Logged // Redeclared empty: no body logging for this (potentially huge) payload
    public void importArchive(byte[] archive) {
    }

}
```

`@LoggedMapping` is the exception: the mappings of every site are merged, a mapping only giving way to one
naming the same parameter at a more specific site (see [MDC Mappings](#mdc-mappings)).

`LoggedFeature` reads these annotations once per resource method, as the application is deployed, so none of
the reflection above happens on a request, and a resource method carrying none of them gets no filter of the
library. An annotation that cannot be read - a `filters` class missing at runtime, say - is reported as the
application starts, and the method logs no body rather than one whose redaction cannot be guaranteed.

## Client calls

The client-side counterpart [LoggedClientFeature](src/main/java/com/chavaillaz/jakarta/rs/client/LoggedClientFeature.java)
logs outgoing JAX-RS Client calls and propagates the current request identifier (from MDC) to the downstream
service as `X-Request-ID`, so a service calling another service exposing its own `@Logged` resource produces a
single, correlated identifier across both sides of the call. A downstream service reading its identifier from
another header (`requestIdHeader` of its configuration) is given it there by the `requestIdHeader` of the client
builder. A call made outside of a request, by a scheduled task for instance, is given a random identifier,
which the lines logging the call carry as well. So is any call whose identifier is not in MDC under the
`requestIdKey` of that builder (`request-id` by default): an application renaming its entry
(`fieldName(REQUEST_ID, ...)`) gives the new name there too, and one leaving it out (`withoutField(REQUEST_ID)`)
loses the correlation.

Unlike `@Logged`, which is resolved per resource method from annotations, `LoggedClientFeature` has no resource
method to attach annotations to: an instance is configured once through its builder and applies to every call
made through the `Client`/`WebTarget` it is registered on. It is never discovered by the container, so a client
the application registers nothing on logs nothing. It is a JAX-RS `Feature` registering the filter and the
interceptor doing the work, each at the priority it needs: register it whole, as below, since
`register(filter, ClientRequestFilter.class)` registers nothing.

```java
client.register(LoggedClientFeature.builder()
        .logRequestBody()
        .logResponseBody()
        .bodyLimit(10_000)
        .bodyFilters(YourBodyFilter.class)
        .build());
```

The identifier is read from MDC on the thread running the filters, which an asynchronous call (`async()`,
`rx()`) runs on the executor of the client, where MDC is empty: the call then carries a random one. Give the
client an executor wrapped with [MdcPropagation](#mdc-propagation-across-threads), for such a call to carry the
identifier of the request making it:

```java
Client client = ClientBuilder.newBuilder()
        .executorService(MdcPropagation.wrap(Executors.newCachedThreadPool()))
        .register(LoggedClientFeature.builder().build())
        .build();
```

It logs `Calling [method] [uri]` before sending the request and `Called [method] [uri] with status [status]
in [duration]ms` once the response is received, the latter at a level derived from the status the same way
as on the server side, which `responseLevel` of its builder changes. The roles are reversed there: a 5xx is
the downstream service failing, which is this application's problem to react to, and a 4xx means this
application sent something that service rejected - a bug on this side rather than somebody else's typo.

A call that gets no response, refused or timed out for instance, has no `Called ...` line, as JAX-RS runs no response
filter for it: the calling code gets a `ProcessingException`, which is its own to log.

If body logging is activated, the body is logged as a further, separate line rather than merged into those
two: the response body is only available if/when the calling code actually reads the response entity, which
may happen after (or not at all after) the `Called ...` line, so there is no single point to merge them into,
unlike the server-side filter.
A response read as a stream (`readEntity(InputStream.class)`) is read once the providers are done with it,
and its body logged once the calling code read that stream to its end, or closed it. Read as anything else, it is
logged as far as its provider read it, so not whole for a `Source` or a `MappingIterator`, which the calling code
goes on reading. As on the server side, a body is cut at 64 KiB by default, which `bodyLimit` changes, and
captured in memory unless `bodyCapture` says otherwise.

For the same reason, only logging the body as a new log line is supported, not adding it to MDC: on the server
side, `@LoggedBody(MDC)` works because a request has a single, well-defined point at which it is known to be
complete, once its response is written, so an MDC entry can be added and removed around exactly that point.
`LoggedClientFeature` has no equivalent point to scope such an entry to, since the response body may become
available only after (or never, relative to) the point the call is considered done, so there is nothing for
an MDC entry holding the body to be reliably paired with.

## MDC propagation across threads

MDC is backed by a thread-local: entries set for a request (by `@Logged` or by application code) are only
visible on the thread that set them, and are lost as soon as the work continues on another thread - a task
submitted to an `ExecutorService`, a manually started `Thread`, a `@Suspended AsyncResponse` resumed from a
different worker, or a reactive resource method.

[MdcPropagation](src/main/java/com/chavaillaz/jakarta/rs/mdc/MdcPropagation.java) copies the calling thread's
MDC context map onto the thread that runs a wrapped task, and restores that thread's own previous context
map once the task completes:

```java
executorService.submit(MdcPropagation.wrap(() -> {
    // Runs with the submitting thread's MDC context map
}));
```

A whole `ExecutorService` can be wrapped instead, so every task submitted to it (through `execute`, `submit`
or `invokeAll`/`invokeAny`) propagates context automatically:

```java
ExecutorService executorService = MdcPropagation.wrap(Executors.newFixedThreadPool(10));
```

On Quarkus, only wrap a pool the application creates, not the executor Quarkus provides (`ManagedExecutor`), nor a
task given to it: that one shares the MDC of the request with the task already, so giving the thread its previous
context map back would remove what the request put in MDC while the task ran.

### CompletableFuture

Every `*Async` method of `CompletableFuture` accepts an `Executor`, so passing a wrapped one to each stage
carries the context along the whole chain: each stage runs with the context restored, and therefore submits
the next one from a thread that already has it.

```java
Executor executor = MdcPropagation.wrap(pool);

CompletableFuture.supplyAsync(() -> load(id), executor)
        .thenApplyAsync(this::render, executor)
        .thenAcceptAsync(response::resume, executor);
```

The `*Async` methods taking no executor run on the common `ForkJoinPool`, which cannot be wrapped. Wrap the
stage functions themselves instead:

```java
CompletableFuture.supplyAsync(MdcPropagation.wrapSupplier(() -> load(id)))
        .thenApplyAsync(MdcPropagation.wrapFunction(this::render))
        .thenAcceptAsync(MdcPropagation.wrapConsumer(response::resume));
```

There is one method per shape (`wrapSupplier`, `wrapFunction`, `wrapConsumer`, `wrapBiFunction`,
`wrapBiConsumer`) rather than more `wrap` overloads, because `Supplier` has the same shape as `Callable` and
`Function` the same as `Consumer`: overloading them would make `wrap(() -> value)` ambiguous rather than
resolving to the one meant.

### @Suspended AsyncResponse

A resource method taking a `@Suspended AsyncResponse` returns before the response exists, and the container
only runs the response filters and writes the entity when `resume` is called - on whatever thread the
application calls it from. Without propagation, that thread carries none of the request's MDC: the library
still logs its own `Processed ...` line with the entries it put for the request, but every other line logged
while completing it - by a response filter or a message body writer of the application, for instance - lands
with no request identifier, no URI and no method.

The `Processed ...` line also holds what the application put in MDC on that thread, unless the thread still
holds the entries of another logged request: the one resuming the response or, on Apache CXF, which goes on with
the response on any thread of the server, one suspended there earlier. What the application put is set aside
then, except what the request itself started with, such as the entries of a servlet filter. As answering a
request removes its entries, a method resuming its own response as well has to resume the one of the other
request first.

Wrapping the response covers the completion however the application got there - a pool, a
`CompletableFuture` chain, a callback from a client library - and covers the timeout handler too, which the
container would otherwise invoke with the unwrapped response on a timer thread:

```java
@GET
public void get(@Suspended AsyncResponse response) {
    AsyncResponse propagating = MdcPropagation.wrap(response);
    pool.execute(() -> propagating.resume(load()));
}
```

On Quarkus REST, resume the response itself rather than a wrapped one, from a pool the application creates and
outside any task propagating MDC. Quarkus goes on with the response on a thread of its own. When the method
serving another request resumes it, or a task of the executor Quarkus provides, that thread shares the MDC of
that other request, so the lines of either may carry entries of the other. When MDC is propagated, a thread
created at that moment starts with a copy of it, which the lines of later requests may then carry.

## Configuration

`LoggedFeature` applies the same configuration to every resource it logs: what varies from a resource to
another is declared on the resource itself with `@LoggedBody` and `@LoggedMapping`. That configuration is a
[LoggedFeatureConfiguration](src/main/java/com/chavaillaz/jakarta/rs/LoggedFeatureConfiguration.java), built
with `LoggedFeatureConfiguration.builder()`:

* **fieldName** / **withoutField**: Renames the MDC entry of a field, for example to align it with other
  applications or with the schema of whatever the logs are shipped to, or leaves the field out of MDC altogether
  (the `Received ...` and `Processed ...` lines show it all the same). The [client feature](#client-calls) reads the
  request identifier there: it has to be given the new name too, and finds none once the field is left out.
* **requestIdHeader**: Header the request identifier is read from and returned in (`X-Request-ID` by default).
* **requestId**: How the request identifier is obtained, for example to always generate it server-side
  when the callers are untrusted, or to read the one a servlet filter put in MDC, which the entry of the library
  replaces.
* **withoutReturnedRequestId**: Stops returning the request identifier to the caller.
* **sensitiveParameters**: Parameters whose value is kept out of the logs (credential names by default, see
  [Credentials in query parameters](#credentials-in-query-parameters)).
* **responseLevel**: Level the `Processed ...` line is logged at, given the response status.
* **bodyCapture**: How bodies are captured (in memory by default), for example to spill very large ones to
  a temporary file.
* **mdcEntries**: Entries of your own describing a request, for example the user an authentication filter
  identified, put along with those of the library and removed with them once the request is done.

The container instantiates the feature, so declare the configuration with a provider resolving it, which the
feature looks up when it logs its first request:

```java
@Provider
public class LoggingConfiguration implements ContextResolver<LoggedFeatureConfiguration> {

    private static final LoggedFeatureConfiguration CONFIGURATION = LoggedFeatureConfiguration.builder()
            .fieldName(REQUEST_ID, "trace-id")
            .requestIdHeader("X-Trace-ID")
            .responseLevel(status -> status == 404 ? Level.INFO : LoggedFeatureConfiguration.levelOf(status))
            .build();

    @Override
    public LoggedFeatureConfiguration getContext(Class<?> type) {
        return CONFIGURATION;
    }

}
```

`getContext` is given the class of the feature asking, and the default configuration applies when it returns
`null`, as without such a resolver. When it fails, it is asked again, every ten seconds at most, each failure
being logged as an error: until it succeeds, the default configuration applies with the value of every parameter
masked, as nothing tells which ones your application keeps out of its logs. An application registering its
providers explicitly can pass the configuration to `new LoggedFeature(configuration)` instead.

The entries of `mdcEntries` are given the request and its resource method, so an annotation of your own can
drive them. An example is available with [UserLogged](src/test/java/com/chavaillaz/jakarta/rs/UserLogged.java)
and [UserLoggingConfiguration](src/test/java/com/chavaillaz/jakarta/rs/UserLoggingConfiguration.java), which:

* Logs a new **user-id** field in MDC
* Logs a new **user-agent** field in MDC for the resources whose `@UserLogged` asks for it
* Reads the **request-id** from another header
* Renames the MDC field of **request-id** to **request-identifier**

An application registers a single `LoggedFeature`, which a container scanning the jars it deploys discovers:
configure it rather than subclass it, as RESTEasy and Jersey keep a single filter of a class on a resource
method, which leaves two features - a subclass next to the one discovered - competing for its requests.

## Contributing

If you have a feature request or found a bug, you can:

- Write an issue
- Create a pull request

If you want to contribute then

- Please write tests covering all your changes
- Ensure you didn't break the build by running `mvn test`
- Fork the repo and create a pull request

## License

This project is under Apache 2.0 License.