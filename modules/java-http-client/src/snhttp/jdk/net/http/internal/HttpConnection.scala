package snhttp.jdk.net.http.internal

import java.io.IOException
import java.net.{ConnectException, URI}
import java.net.http.{HttpHeaders, HttpRequest, HttpResponse}
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpClient.{Redirect, Version}
import java.net.http.HttpResponse.{BodyHandler, BodySubscriber}
import java.nio.ByteBuffer
import java.nio.channels.{ClosedChannelException, UnresolvedAddressException}
import java.nio.charset.StandardCharsets
import java.util.{Map as JMap, List as JList, Optional}
import java.util.concurrent.Flow
import java.util.concurrent.{CompletableFuture, SubmissionPublisher}
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.{SSLHandshakeException, SSLKeyException, SSLPeerUnverifiedException}

import scala.jdk.javaapi.CollectionConverters.asScala
import scala.scalanative.libc.stddef.NULL as NullPtr
import scala.scalanative.libc.stdio.SEEK_SET
import scala.scalanative.meta.LinktimeInfo.isWindows
import scala.scalanative.unsafe.{
  Ptr,
  CSize,
  CStruct1,
  CStruct3,
  Tag,
  UnsafeRichInt,
  UnsafeRichLong,
  Zone,
}
import scala.scalanative.unsafe.{alloc, fromCString, fromCStringSlice, toCString}
import scala.scalanative.unsafe.CQuote as c
import scala.scalanative.unsigned.UnsignedRichInt

import _root_.snhttp.experimental.curl.curl
import _root_.snhttp.experimental.curl.libcurl.{CURLSSLOPT_NATIVE_CA, CurlHandle}
import _root_.snhttp.experimental.openssl.libssl
import _root_.snhttp.experimental.openssl.libssl.{SSL_CTX, SSL_VERIFY}
import _root_.snhttp.experimental.curl.curl.CurlException
import _root_.snhttp.experimental.curl.curl.{
  CurlReadCallback,
  CurlHeaderCallback,
  CurlWriteCallback,
  CurlSeekCallback,
  CurlSslCtxCallback,
}
import _root_.snhttp.experimental.curl.curl.{
  CurlEasy,
  CurlMsg,
  CurlSList,
  CurlFollow,
  CurlOption,
  CurlHttpVersion,
  CurlMsgCode,
  CurlErrCode,
  CurlReadFunc,
  CurlWriteFunc,
  CurlSeekFunc,
  CurlSocketCallback,
  CurlOff,
}
import _root_.snhttp.experimental.curl.curl.CurlMsgData.asErrCode
import _root_.snhttp.jdk.net.http.{HttpClientImpl, HttpResponseImpl, ResponseInfoImpl}
import _root_.snhttp.jdk.net.http.HttpClientImpl.{SslCtxCustomData, ClientCert}
import _root_.snhttp.jdk.net.http.HttpClientImpl.SslCtxCustomData.*
import _root_.snhttp.jdk.net.http.HttpClientImpl.ClientCert.*

/** Represents one HTTP transfer backed by a libcurl easy handle. */
private[http] final class HttpConnection[T](
    request: HttpRequest,
    response: CompletableFuture[HttpResponse[T]],
    responseBodyHandler: BodyHandler[T],
    client: HttpClientImpl,
) extends AutoCloseable:

  import HttpConnection.*

  given Zone = client.zone

  private[snhttp] val easy = CurlEasy()
  /*
   * When `CurlSList`(alias `curl_slist`) option is passed to `curl_easy_setopt`, libcurl does not
   * copy the entire list so you **must** keep it around until you no longer use this _handle_ for a
   * transfer before you call `curl_slist_free_all` on the list.
   */
  private var slist: Optional[CurlSList] = Optional.empty()
  private val registered = AtomicBoolean(false)
  private val closed = AtomicBoolean(false)

  private val respBodyPublisher: SubmissionPublisher[JList[ByteBuffer]] =
    new SubmissionPublisher[JList[ByteBuffer]](client._executor, Flow.defaultBufferSize())
  private val respBodyReceived =
    AtomicBoolean(false)

  /* Most operations concentrate in one thread, no data racing */
  private val redirPolicy = client.builder._redirect
  private var redirRejected = false
  private var redirStatusCode = 0
  // Last used effective request method and URI, which may be rewritten by multi-hop redirects.
  private var effectiveRequestMethod = request.method()
  private var effectiveRequestURI = request.uri()

  private final def inspectResponseHeader(header: String): Unit = {
    // Example of response header lines:
    //
    // ```
    // < HTTP/2 307
    // < Location: https://httpbingo.org/get
    // ```
    //
    // ```
    // < HTTP/2 307
    // < Location: /put
    // ```
    if (header.startsWith("HTTP/"))
      redirStatusCode = header
        .dropWhile(_ != ' ')
        .trim
        .takeWhile(_.isDigit)
        .toIntOption
        .getOrElse(0)

    if (
      redirPolicy != Redirect.NEVER
      && is3xxRedirStatusCode(redirStatusCode)
      && header.regionMatches(true, 0, "Location:", 0, "Location:".length())
    ) {
      val redirectURI = effectiveRequestURI.resolve(header.substring("Location:".length()).trim())
      val redirectsFromHTTPS = effectiveRequestURI.getScheme().equalsIgnoreCase("https")
      val redirectsToHTTP = redirectURI.getScheme().equalsIgnoreCase("http")

      if redirPolicy == Redirect.NORMAL && redirectsFromHTTPS && redirectsToHTTP
      then redirRejected = true
      else {
        // Once NORMAL upgrades to HTTPS, restrict every later redirect to HTTPS as well.
        if (redirPolicy == Redirect.NORMAL && redirectURI.getScheme().equalsIgnoreCase("https"))
          easy.setCStringOption(CurlOption.REDIR_PROTOCOLS_STR, c"https")

        val redirectedMethod =
          rewriteRequestMethodForRedirect(redirStatusCode, effectiveRequestMethod)
        if (redirectedMethod == "GET" && effectiveRequestMethod != "GET") {
          // Before libcurl 8.13, CURLOPT_FOLLOWLOCATION always reused CURLOPT_CUSTOMREQUEST.
          // Reset both the custom method and transfer mode before libcurl creates the follow-up.
          easy.setCStringOption(CurlOption.CUSTOMREQUEST, null)
          easy.setCLongOption(CurlOption.HTTPGET, 1.toSize)
        }

        effectiveRequestURI = redirectURI
        effectiveRequestMethod = redirectedMethod
      }
    }
  }

  /**
   * invoke when receiving header data, this callback will be invoked to assemble necessary response
   * info and initialize the `BodyHandler` to transform the response body.
   */
  private final def ensureResponseInitialized(): Unit = {
    val version = easy.info.version match
      case CurlHttpVersion.VERSION_3   => Version.valueOf("HTTP_3")
      case CurlHttpVersion.VERSION_2_0 => Version.HTTP_2
      case CurlHttpVersion.VERSION_1_1 => Version.HTTP_1_1
      case _ => throw new IllegalStateException(s"Unexpected HTTP version: ${easy.info.version}")

    val statusCode = easy.info.responseCode
    val jmap = JMap.ofEntries(
      easy.info.headers
        .mapValues(xs => JList.of(xs.toSeq*))
        .map((k, v) => JMap.entry(k, v))
        .toSeq*,
    )
    val headers = HttpHeaders.of(jmap, (_, _) => true)
    val respInfo = ResponseInfoImpl(statusCode, version, headers)
    val respBodySubscriber = responseBodyHandler(respInfo)
    respBodyPublisher.subscribe(respBodySubscriber)

    val effectiveRequest =
      if effectiveRequestURI != request.uri() || effectiveRequestMethod != request.method()
      then
        buildRedirectedRequest(
          prevRequest = request,
          uri = effectiveRequestURI,
          method = effectiveRequestMethod,
          version = version,
        )
      else //
        request

    val body = respBodySubscriber.getBody()
    val resp = HttpResponseImpl(
      effectiveRequest,
      respInfo,
      body,
      // _sslSession = easy.info.sslSession,
      _connectionLabel = Optional.of(easy.info.connID.toString()),
    )

    val _ = body.whenCompleteAsync(
      (_, exc) =>
        if exc == null && !response.isDone()
        then response.complete(resp): Unit
        else response.completeExceptionally(exc): Unit,
      client._executor,
    )
  }

  private val headerData = alloc[CurlHeaderData]()
  if (headerData == NullPtr)
    throw CurlException("Failed to allocate memory for curl header callback data")
  headerData.inspectResponseHeader = inspectResponseHeader

  private val writeData = alloc[CurlRecvData]()
  if (writeData == NullPtr)
    throw CurlException("Failed to allocate memory for curl callback data")
  writeData.isBodyReceived = respBodyReceived
  writeData.ensureResponseInitialized = ensureResponseInitialized
  writeData.publisher = respBodyPublisher

  private var readData: Ptr[CurlSendData] = null
  // alloc[CurlSendData]()
  // if (readData == NullPtr)
  //   closeExceptionally(new CurlException("Failed to allocate memory for CurlReadData"))

  try //
    init()
  catch
    case exc: Throwable =>
      close()
      throw exc

  def assignCurlErrMsg(msg: CurlMsg): Unit = {
    if (closed.get())
      throw new IllegalStateException("CurlMsg has already been assigned/done")

    // TODO: If `CURLOPT_ERRORBUFFER` was set with `curl_easy_setopt` there can
    // be an error message stored in the error buffer when non-zero is returned.
    val code = msg.msg
    val err = msg.data

    code match
      case CurlMsgCode.DONE => // data is CurlErrCode
        val errCode = err.asErrCode
        if {
          errCode != CurlErrCode.OK
          // it's ok to ignore `UNSUPPORTED_PROTOCOL` error
          // when redirect is blocked from `NORMAL` redirect policy
          && !(errCode == CurlErrCode.UNSUPPORTED_PROTOCOL && redirRejected)
        } //
        then {
          val exc = excFromErrCode(errCode)
          closeExceptionally(exc)
        } //
        else {
          // HEAD or 3xx code might not have body, so ensure response is initialized
          if (!respBodyReceived.get())
            ensureResponseInitialized()
          respBodyPublisher.close()
          close()
        }
      case _ => // data is CVoidPtr
        val errStr = fromCString(err.asInstanceOf[Ptr[Byte]])
        closeExceptionally(
          new CurlException(
            s"CURL message indicates error: code ${code}, data (recast to String) is ${errStr}",
          ),
        )
  }

  def close(): Unit =
    if (!closed.compareAndExchange(false, true)) {
      client.unregisterConnection(this): Unit
      slist.map(_.freeAll()): Unit
      easy.cleanup()

      if (readData != null && readData.instream != null) {
        try readData.instream.close()
        catch case _: IOException => ()

        readData.instream = null
        // `readData` itself is managed by the Zone, so no need to free it explicitly.
      }
    }

  inline def closeExceptionally(exc: Throwable): Unit =
    respBodyPublisher.closeExceptionally(exc)
    response.completeExceptionally(exc): Unit
    close()

  /**
   * Setup options for this connection based on the `request` and `client` config.
   */
  private def init(): Unit = {
    // easy.setCLongOption(CurlOption.VERBOSE, 1.toSize)
    easy.setPtrOption(CurlOption.SHARE, client.share.ref)
    easy.setCStringOption(CurlOption.USERAGENT, c"sn-java-http-client/0.0.0")
    easy.setCStringOption(CurlOption.URL, toCString(request.uri().toString()))

    val httpVersion = request.version()
    if (httpVersion.isPresent()) {
      val h3 = Version.valueOf("HTTP_3")
      val version = httpVersion.get() match
        case Version.HTTP_1_1 => CurlHttpVersion.VERSION_1_1
        case Version.HTTP_2   => CurlHttpVersion.VERSION_2TLS
        case h3               => CurlHttpVersion.VERSION_3
      easy.setCLongOption(CurlOption.HTTP_VERSION, version.value)
    }

    // Set connect timeout and read timeout
    client.builder._connectTimeout
      .map(duration => duration.toMillis())
      .map(ms => easy.setCLongOption(CurlOption.CONNECTTIMEOUT_MS, ms.toSize))
    request
      .timeout()
      .map(duration => duration.toMillis())
      .map(ms => easy.setCLongOption(CurlOption.TIMEOUT_MS, ms.toSize))

    val _ = redirPolicy match
      case Redirect.NEVER =>
        easy.setCLongOption(CurlOption.FOLLOWLOCATION, CurlFollow.DISABLED.value)
      case Redirect.ALWAYS =>
        easy.setCLongOption(CurlOption.FOLLOWLOCATION, CurlFollow.OBEYCODE.value)
      case Redirect.NORMAL =>
        easy.setCLongOption(CurlOption.FOLLOWLOCATION, CurlFollow.OBEYCODE.value)
        if (request.uri().getScheme().equalsIgnoreCase("https"))
          // DO NOT follow downgraded http scheme redirects
          easy.setCStringOption(CurlOption.REDIR_PROTOCOLS_STR, c"https")
    /*
     * Extra notes after setting `CURLOPT_FOLLOWLOCATION`:
     *
     * When this option is used in combination with telling libcurl to follow redirects with
     * `CURLOPT_FOLLOWLOCATION`, the data might need to be rewound and sent again. The
     * `CURLOPT_SEEKFUNCTION` can then be invoked for that rewind operation.
     */

    /**
     * Notes from upstream libcurl documentation:
     *
     *   1. The existing list should be passed as the first argument and the new list is returned
     *      from this function.
     *   2. Pass in NULL in the list argument to create a new list.
     *   3. The specified string has been appended when this function returns.
     *   4. `curl_slist_append` copies the string.
     *
     * Refs:
     *
     *   1. https://curl.se/libcurl/c/CURLOPT_HTTPHEADER.html
     *   2. https://curl.se/libcurl/c/curl_slist_append.html
     */
    val headers = request.headers().map()
    val expectHeader = if request.expectContinue() then c"Expect: 100-continue" else c"Expect:"
    if headers.isEmpty()
    then {
      // reset the `Content-Type` and `Accept` header of curl to empty
      val _slist = CurlSList(c"Content-Type:", c"Accept:", expectHeader)
      slist = Optional.of(_slist)
      easy.setSlistOption(CurlOption.HTTPHEADER, _slist)
    } else {
      var headerStrs = asScala(headers)
        .map { (key, values) =>
          asScala(values).map { v =>
            s"${key}: ${v}"
          }
        }
        .flatten
        .toSeq
        .map(toCString(_))

      if (!headers.containsKey("Content-Type"))
        headerStrs = headerStrs :+ c"Content-Type:"
      if (!headers.containsKey("Accept"))
        headerStrs = headerStrs :+ c"Accept:"
      headerStrs = headerStrs :+ expectHeader

      val _slist = CurlSList(headerStrs*)
      slist = Optional.of(_slist)
      easy.setSlistOption(CurlOption.HTTPHEADER, _slist)
    }

    /**
     * Set write data callback and data pointer
     */
    easy.setPtrOption(CurlOption.WRITEDATA, writeData)
    easy.setFuncPtrOption(CurlOption.WRITEFUNCTION, writeDataCallback.asFuncPtr)

    /**
     * Set response header data callback and data pointer
     */
    easy.setPtrOption(CurlOption.HEADERDATA, headerData)
    easy.setFuncPtrOption(CurlOption.HEADERFUNCTION, headerDataCallback.asFuncPtr)

    /**
     * TLS options
     */
    val customTls = client.builder._sslContext.isPresent() || client.builder._sslParams.isPresent()
    if isWindows then
      if (!customTls || client._sslCtxCustomData.trustStore == null)
        easy.setCLongOption(CurlOption.SSL_OPTIONS, CURLSSLOPT_NATIVE_CA)

    if (customTls) {
      if (client._sslCtxCustomData.insecure == 1) {
        easy.setCLongOption(CurlOption.SSL_VERIFYPEER, 0.toSize)
        easy.setCLongOption(CurlOption.SSL_VERIFYHOST, 0.toSize)
      }

      easy.setPtrOption(CurlOption.SSL_CTX_DATA, client._sslCtxCustomData)
      easy.setFuncPtrOption(CurlOption.SSL_CTX_FUNCTION, sslCtxCallback.asFuncPtr)
    }

    /**
     * set up request method and body for POST, etc.
     */
    if (request.bodyPublisher().isPresent()) {
      // && request.bodyPublisher().get().contentLength() != 0
      val bodyPublisher = request.bodyPublisher().get()
      val contentLength = bodyPublisher.contentLength()
      // cache 4MB of data to make seekable input stream
      val subscriber =
        if contentLength >= 0 && contentLength <= MAX_SEEKABLE_BYTES
        then new CurlBodyUploader(maxCachedBytes = MAX_SEEKABLE_BYTES)
        else new CurlBodyUploader(maxCachedBytes = 0)
      bodyPublisher.subscribe(subscriber)

      readData = alloc[CurlSendData]()
      if (readData == NullPtr) {
        if (!response.isDone())
          closeExceptionally(new CurlException("Failed to allocate memory for CurlReadData"))
        return ()
      }
      readData.instream = subscriber.getBody().toCompletableFuture().get()

      easy.setCLongOption(CurlOption.UPLOAD, 1.toSize)
      easy.setPtrOption(CurlOption.READDATA, readData)
      easy.setFuncPtrOption(CurlOption.READFUNCTION, readDataCallback.asFuncPtr)
      easy.setPtrOption(CurlOption.SEEKDATA, readData)
      easy.setFuncPtrOption(CurlOption.SEEKFUNCTION, seekCallback.asFuncPtr)

      val sizeOption =
        if request.method() == "POST" then CurlOption.POSTFIELDSIZE_LARGE
        else CurlOption.INFILESIZE_LARGE
      easy.setCLongOption(sizeOption, contentLength.toSize)
    }

    // NOTES:
    // `CURLOPT_POSTFIELDS` implied POST,
    // so postpone setting method until here.
    val _method_ret = request.method() match
      case "GET" =>
        easy.setCLongOption(CurlOption.HTTPGET, 1.toSize)
      case "HEAD" =>
        easy.setCLongOption(CurlOption.NOBODY, 1.toSize)
      case "POST" =>
        easy.setCLongOption(CurlOption.POST, 1.toSize)
      case "CONNECT" =>
        easy.setCLongOption(CurlOption.CONNECT_ONLY, 1.toSize)
      case m @ ("PUT" | "DELETE" | "OPTIONS" | "TRACE" | "PATCH") =>
        easy.setCStringOption(CurlOption.CUSTOMREQUEST, toCString(m))
      case other =>
        throw new UnsupportedOperationException(
          s"HTTP method ${other} is not supported yet",
        )

    /*
     * TODO: set error buffer? https://curl.se/libcurl/c/CURLOPT_ERRORBUFFER.html
     */

    if (!registered.compareAndExchange(false, true))
      client.registerConnection(this): Unit
  }

  private inline def requireNonShutdown(): Unit =
    if (closed.get())
      throw new IllegalStateException("HttpConnection has been Closed")

private[http] object HttpConnection:

  final val MAX_SEEKABLE_BYTES = 4 * 1024 * 1024L

  /*
   * 301 - 301 = 0
   * 302 - 301 = 1
   * 303 - 301 = 2
   * 307 - 301 = 6
   * 308 - 301 = 7
   *
   * bitmask = (1 << 0) | (1 << 1) | (1 << 2) | (1 << 6) | (1 << 7) = 199 = 0xC7
   */
  private inline def is3xxRedirStatusCode(statusCode: Int): Boolean =
    val offset = statusCode - 301
    offset >= 0 && offset <= 7 && ((0xc7 & (1 << offset)) != 0)

  private inline def rewriteRequestMethodForRedirect(
      statusCode: Int,
      method: String,
  ): String =
    statusCode match
      case 301 | 302 if method == "POST" => "GET"
      case 303 if method != "HEAD"       => "GET"
      case _                             => method

  private def buildRedirectedRequest(
      prevRequest: HttpRequest,
      uri: URI,
      method: String,
      version: Version,
  ): HttpRequest =
    val bodyPublisher =
      if method == prevRequest.method()
      then prevRequest.bodyPublisher().orElse(BodyPublishers.noBody())
      else BodyPublishers.noBody()
    HttpRequest
      .newBuilder(prevRequest, (_, _) => true)
      .uri(uri)
      .method(method, bodyPublisher)
      .version(version)
      .build()

  type CurlHeaderData = CStruct1[Function1[String, Unit]]
  given Tag[CurlHeaderData] = Tag.materializeCStruct1Tag[Function1[String, Unit]]
  extension (struct: CurlHeaderData)
    def inspectResponseHeader: Function1[String, Unit] = struct._1
    def inspectResponseHeader_=(value: Function1[String, Unit]): Unit = !struct.at1 = value

  type CurlSendData = CStruct1[DelegateSeekableInputStream]
  given Tag[DelegateSeekableInputStream] = Tag.materializeClassTag[DelegateSeekableInputStream]
  given Tag[CurlSendData] = Tag.materializeCStruct1Tag[DelegateSeekableInputStream]
  extension (inline struct: CurlSendData)
    inline def instream: DelegateSeekableInputStream = struct._1
    inline def instream_=(value: DelegateSeekableInputStream): Unit = !struct.at1 = value

  type CurlRecvData = CStruct3[
    AtomicBoolean, // Ptr[atomic_bool] // flag for resp body received
    Function0[Unit], // resp body received callback
    SubmissionPublisher[JList[ByteBuffer]], // publisher for response body chunks
  ]
  given Tag[CurlRecvData] = Tag.materializeCStruct3Tag[
    AtomicBoolean,
    Function0[Unit],
    SubmissionPublisher[JList[ByteBuffer]],
  ]
  // scalafmt: { maxColumn = 150 }
  extension (inline struct: CurlRecvData)
    inline def isBodyReceived: AtomicBoolean = struct._1
    inline def isBodyReceived_=(value: AtomicBoolean): Unit = !struct.at1 = value
    inline def ensureResponseInitialized: Function0[Unit] = struct._2
    inline def ensureResponseInitialized_=(value: Function0[Unit]): Unit = !struct.at2 = value
    inline def publisher: SubmissionPublisher[JList[ByteBuffer]] = struct._3
    inline def publisher_=(value: SubmissionPublisher[JList[ByteBuffer]]): Unit = !struct.at3 = value
  // scalafmt: { maxColumn = 120 }

  /**
   * Callback function for writing response body data.
   *
   * Implementation notes:
   *
   * The main purpose of this function is to adapt the curl write data to our BodySubscriber.
   *
   * Refs:
   *
   *   1. [CURLOPT_WRITEFUNCTION](https://curl.se/libcurl/c/CURLOPT_WRITEFUNCTION.html)
   *   2. [libcurl example - getinmemory.c](https://curl.se/libcurl/c/getinmemory.html)
   */
  final val writeDataCallback = CurlWriteCallback.fromScalaFunction {
    (payload: Ptr[Byte], size: CSize, nmemb: CSize, userdata: Ptr[?]) =>
      val writedata = userdata.asInstanceOf[Ptr[CurlRecvData]]

      // Only invoke on the first body chunk, after headers are available.
      if (!writedata.isBodyReceived.compareAndExchange(false, true))
        writedata.ensureResponseInitialized()

      // it's safe to cast UInt ot Int here
      // Curl guarantees that MAX_WRITE_SIZE does not exceed Int.MaxValue.
      val ssize = (size * nmemb).toInt
      val bb = ByteBuffer.allocate(ssize)
      for i <- 0 until ssize do bb.put(!(payload + i))
      bb.flip()

      val offered = writedata.publisher.submit(JList.of(bb))
      size * nmemb
  }

  final val readDataCallback = CurlReadCallback.fromScalaFunction {
    (buffer: Ptr[Byte], size: CSize, nmemb: CSize, userdata: Ptr[?]) =>
      val readdata = userdata.asInstanceOf[Ptr[CurlSendData]]
      val is = readdata.instream
      val loaded = is.readNBytes((size * nmemb).toInt)

      for i <- 0 until loaded.size
      do //
        !(buffer + i) = loaded(i)

      loaded.size.toUSize
  }

  final val headerDataCallback = CurlHeaderCallback.fromScalaFunction {
    (payload: Ptr[Byte], size: CSize, nmemb: CSize, userdata: Ptr[?]) =>
      userdata
        .asInstanceOf[Ptr[CurlHeaderData]]
        .inspectResponseHeader(
          // curl doesn't ensure the provided header line is `\0`-terminated
          fromCStringSlice(payload, size * nmemb, StandardCharsets.ISO_8859_1),
        )
      size * nmemb
  }

  final val seekCallback = CurlSeekCallback.fromScalaFunction { (userdata: Ptr[?], offset: CurlOff, origin: Int) =>
    val readdata = userdata.asInstanceOf[Ptr[CurlSendData]]
    val instream = readdata.instream

    // From curl documentation <https://curl.se/libcurl/c/CURLOPT_SEEKFUNCTION.html>
    //
    // origin gets `SEEK_SET`, `SEEK_CUR` or `SEEK_END`,
    // although libcurl currently only passes SEEK_SET.
    val ret =
      if (origin != SEEK_SET)
        CurlSeekFunc.FAIL
      else {
        try
          if instream.seek(offset)
          then CurlSeekFunc.OK
          else CurlSeekFunc.CANTSEEK
        catch
          case exc: Throwable =>
            CurlSeekFunc.CANTSEEK
      }

    ret
  }

  final inline def errMsgWithCode(inline code: CurlErrCode) =
    s"Http Connection error: CurlErrCode=${code} (${curl.getStrError(code)})"
  final inline def excFromErrCode(inline err: CurlErrCode): Throwable =
    CURL_ERR_CODE_TO_JAVA_THROWABLE.getOrElse(err, ConnectException(errMsgWithCode(err)))

  // scalafmt: { maxColumn = 300, align.preset = most }
  final lazy val CURL_ERR_CODE_TO_JAVA_THROWABLE: Map[CurlErrCode, Throwable] = Map(
    CurlErrCode.COULDNT_RESOLVE_HOST     -> ConnectException(errMsgWithCode(CurlErrCode.COULDNT_RESOLVE_HOST)).initCause(UnresolvedAddressException()),
    CurlErrCode.COULDNT_CONNECT          -> ConnectException(errMsgWithCode(CurlErrCode.COULDNT_CONNECT)).initCause(ClosedChannelException()),
    CurlErrCode.OPERATION_TIMEDOUT       -> HttpConnectTimeoutException(errMsgWithCode(CurlErrCode.OPERATION_TIMEDOUT)),
    CurlErrCode.PEER_FAILED_VERIFICATION -> SSLHandshakeException(errMsgWithCode(CurlErrCode.PEER_FAILED_VERIFICATION)),
    CurlErrCode.SSL_CONNECT_ERROR        -> SSLHandshakeException(errMsgWithCode(CurlErrCode.SSL_CONNECT_ERROR)),
    /* Unverified mapping */
    CurlErrCode.SSL_INVALIDCERTSTATUS -> SSLPeerUnverifiedException(errMsgWithCode(CurlErrCode.SSL_INVALIDCERTSTATUS)),
    CurlErrCode.SSL_CLIENTCERT        -> SSLKeyException(errMsgWithCode(CurlErrCode.SSL_CLIENTCERT)),
  )
  // scalafmt: { maxColumn = 100 }

  final val sslCtxCallback = CurlSslCtxCallback.fromScalaFunction {
    (_: Ptr[CurlHandle], sslCtx: Ptr[?], clientp: Ptr[?]) =>
      val curlCtx = sslCtx.asInstanceOf[Ptr[SSL_CTX]]
      val customData = clientp.asInstanceOf[Ptr[SslCtxCustomData]]
      var code = 0

      libssl.SSL_CTX_set_security_level(curlCtx, customData.securityLevel)

      if (customData.lengthOfclientCerts > 0) {
        val certs = customData.clientCerts
        for i <- 0 until customData.lengthOfclientCerts
        do {
          val cert = !(certs + i)
          val rcode = libssl.SSL_CTX_use_cert_and_key(curlCtx, cert.cert, cert.pkey, cert.chain, 0)
          // On success, the functions return 1
          if (rcode != 1)
            code += 1
        }

        libssl.SSL_CTX_set_verify(curlCtx, SSL_VERIFY.PEER | SSL_VERIFY.FAIL_IF_NO_PEER_CERT, null)
      }

      if (customData.trustStore != null)
        libssl.SSL_CTX_set_cert_store(curlCtx, customData.trustStore)

      /**
       * TODO:
       *
       *   1. Add support for SslCtxParameters
       */

      if code == 0
      then CurlErrCode.OK
      else CurlErrCode.SSL_ENGINE_INITFAILED
  }

end HttpConnection
