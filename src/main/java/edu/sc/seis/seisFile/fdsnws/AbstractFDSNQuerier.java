package edu.sc.seis.seisFile.fdsnws;

import java.io.*;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.UUID;
import java.util.zip.GZIPInputStream;

import javax.xml.XMLConstants;
import javax.xml.stream.XMLEventReader;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import javax.xml.transform.stax.StAXSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import javax.xml.validation.Validator;

import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.*;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.util.Timeout;
import org.codehaus.stax2.XMLEventReader2;
import org.codehaus.stax2.XMLInputFactory2;
import org.codehaus.stax2.XMLStreamReader2;
import org.codehaus.stax2.validation.XMLValidationSchema;
import org.codehaus.stax2.validation.XMLValidationSchemaFactory;
import org.xml.sax.SAXException;

import edu.sc.seis.seisFile.BuildVersion;

import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;


public abstract class AbstractFDSNQuerier implements AutoCloseable {

    private static final long MAX_MEM_BUFFER = 64*1024;

    public AbstractFDSNQuerier() {}

    public abstract URI formURI() throws URISyntaxException;

    public abstract URL getSchemaURL();

    public void connect() throws URISyntaxException, FDSNWSException {
        connectionUri = formURI();
        RequestConfig.Builder requestConfigBuilder = RequestConfig.custom()
                .setConnectionRequestTimeout(getConnectTimeout())
                .setRedirectsEnabled(true);
        if (getProxyHost() != null) {
            HttpHost proxy = new HttpHost(getProxyProtocol(), getProxyHost(), getProxyPort());
            requestConfigBuilder.setProxy(proxy);
        }
        PoolingHttpClientConnectionManager manager = PoolingHttpClientConnectionManagerBuilder
                .create()
                .setDefaultSocketConfig(SocketConfig.custom()
                        .setSoTimeout(getReadTimeout())
                        .build()
                )
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(getConnectTimeout())
                        .build()
                )
                .build();
        HttpClientBuilder httpClientBuilder = HttpClientBuilder.create()
                .setConnectionManager(manager)
                .setDefaultRequestConfig(requestConfigBuilder.build());
        try (CloseableHttpClient httpClient = httpClientBuilder.build()) {
            HttpGet request = new HttpGet(connectionUri);
            request.setHeader("User-Agent", getUserAgent());
            request.setHeader("Accept", getAcceptHeader());
            if (this.token != null && this.token.length()>3) {
                request.setHeader(AUTHORIZATION_HEADER, "Bearer "+getToken());
            }
            TimeQueryLog.add(connectionUri);

            httpClient.execute(request, response -> {
                this.response = response;
                try {
                    processConnection(response);
                } catch (FDSNWSException | XMLStreamException | URISyntaxException e) {
                    throw new RuntimeException(e);
                }
                return 0;
            });
        } catch(IOException e) {
            throw new FDSNWSException("Problem with connection", e, connectionUri);
        } catch(RuntimeException e) {
            throw new FDSNWSException("At-runtime problem with connection", e, connectionUri);
        }

    }

    public void setToken(String token) {
        this.token = token;
    }

    protected String getToken() {
        return token;
    }

    protected void processConnection(ClassicHttpResponse response) throws IOException, FDSNWSException, XMLStreamException, URISyntaxException {
        responseCode = response.getCode();
        if (responseCode == 204) {
            empty = true;
            response.close();
            return;
        } else if (responseCode != 200) {
            error = true;
            errorMessage = "Code: " + responseCode + " " + extractErrorMessage(response);
            response.close();
            throw new FDSNWSException(errorMessage, connectionUri, responseCode);
        }
        HttpEntity entity = response.getEntity();
        long length = entity.getContentLength();
        if (length > 0 && length <= MAX_MEM_BUFFER) {
            ByteArrayOutputStream byteStream = new ByteArrayOutputStream((int) length);
            entity.writeTo(byteStream);
            inputStream = new ByteArrayInputStream(byteStream.toByteArray());
        } else {
            // buffer content to disk if large, due to http5 client closing connection
            // before stax can finish parsing xml
            Path tempFilePath = Files.createTempFile(UUID.randomUUID().toString(), ".xml");
            try (InputStream in = entity.getContent()) {
                Files.copy(in, tempFilePath, REPLACE_EXISTING);
            }
            tempFile = tempFilePath.toFile();
            tempFile.deleteOnExit();
            inputStream = new BufferedInputStream(new FileInputStream(tempFile));
        }
    }

    public static void validate(XMLStreamReader reader, URL schemaURL) throws SAXException, IOException {
        SchemaFactory factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
        Schema schema = factory.newSchema(schemaURL);
        Validator validator = schema.newValidator();
        // StringWriter buf = new StringWriter();
        // Result result = new StaXResult(buf);
        validator.validate(new StAXSource(reader), null);
    }

    public void outputRaw(OutputStream out) throws MalformedURLException, IOException, URISyntaxException,
            FDSNWSException {
        connect();
        outputRaw(getInputStream(), out);
    }

    public void outputRaw(InputStream in, OutputStream out) throws IOException {
        BufferedInputStream bufIn = new BufferedInputStream(in);
        BufferedOutputStream bufOut = new BufferedOutputStream(out);
        byte[] buf = new byte[1024];
        int numRead = bufIn.read(buf);
        while (numRead != -1) {
            bufOut.write(buf, 0, numRead);
            numRead = bufIn.read(buf);
        }
        bufIn.close(); // close as we hit EOF
        bufOut.flush();// only flush in case outside wants to write more
    }

    public String getRawXML() throws IOException {
        StringWriter out = new StringWriter();
        checkConnectionInitiated();
        BufferedReader in = new BufferedReader(new InputStreamReader(getInputStream()));
        char[] buf = new char[1024];
        int numRead = in.read(buf);
        while (numRead != -1) {
            out.write(buf, 0, numRead);
            numRead = in.read(buf);
        }
        in.close();
        out.close();
        return out.toString();
    }

    public boolean isError() {
        checkConnectionInitiated();
        return error;
    }

    public String getErrorMessage() {
        checkConnectionInitiated();
        return errorMessage;
    }

    public boolean isEmpty() {
        checkConnectionInitiated();
        return empty;
    }

    public InputStream getInputStream() {
        checkConnectionInitiated();
        return inputStream;
    }

    /**
     * returns the URI that was used to open the connection. This may be null if
     * connect() has not yet been called. formUri() can be used to get the URI
     * without connecting.
     *
     * @return
     */
    public URI getConnectionUri() {
        return connectionUri;
    }

    public boolean isConnectionInitiated() {
        return response != null;
    }

    public void checkConnectionInitiated() {
        if (!isConnectionInitiated()) {
            throw new RuntimeException("Not connected yet");
        }
    }

    public XMLEventReader getReader() throws XMLStreamException, URISyntaxException {
        if (reader == null && inputStream != null) {
            XMLInputFactory2 factory = (XMLInputFactory2)XMLInputFactory.newInstance();
            XMLStreamReader2 sr = (XMLStreamReader2)factory.createXMLStreamReader(getConnectionUri().toString(),
                                                                                  getInputStream());
            if (isValidate()) {
                try {
                    XMLValidationSchema schema = schemaCache.get(getSchemaURL());
                    if (schema == null) {
                        if (sfactory == null) {
                            sfactory = XMLValidationSchemaFactory.newInstance(XMLValidationSchema.SCHEMA_ID_W3C_SCHEMA);
                        }
                        schema = sfactory.createSchema(getSchemaURL());
                        schemaCache.put(getSchemaURL(), schema);
                    }
                    sr.validateAgainst(schema);
                } catch(XMLStreamException e) {
                    throw new RuntimeException("should not happen, can't load schema in jar: " + getSchemaURL(), e);
                }
            }
            reader = (XMLEventReader2)factory.createXMLEventReader(sr);
        }
        return reader;
    }

    public static String extractErrorMessage(ClassicHttpResponse response) {
        String out = "";
        BufferedReader errReader = null;
        try {
            HttpEntity entity = response.getEntity();
            InputStream inError = entity.getContent();
            if (inError == null) {
                out = "<Empty Error Message From Server>";
            } else {
                if ("gzip".equals(entity.getContentEncoding())) {
                    inError = new GZIPInputStream(inError);
                }
                int maxLines = 1000;
                int lineNum = 0;
                errReader = new BufferedReader(new InputStreamReader(inError));
                for (String line; (line = errReader.readLine()) != null && lineNum < maxLines;) {
                    out += line + "\n";
                    lineNum++;
                }
                if (lineNum == maxLines) {
                    out += "...output truncated at " + maxLines + " lines.";
                }
            }
        } catch(IOException e) {
            out += "\nException reading error stream: " + e.toString();
        } finally {
            if (errReader != null)
                try {
                    errReader.close();
                } catch(IOException e) {
                    // oh well
                }
        }
        return out;
    }

    public String getAcceptHeader() {
        return acceptHeader;
    }

    /** set the Accept: html header, default is application/xml.
     *
     */
    public void setAcceptHeader(String acceptHeader) {
        this.acceptHeader = acceptHeader;
    }

    public void setUserAgent(String userAgent) {
        this.userAgent = userAgent;
    }

    public String getUserAgent() {
        return userAgent;
    }

    public void setProxyHost(String proxyHost) {
        this.proxyHost = proxyHost;
    }

    public String getProxyHost() {
        return proxyHost;
    }

    public void setProxyPort(int proxyPort) {
        this.proxyPort = proxyPort;
    }

    public int getProxyPort() {
        if (proxyPort <= 0) {
          return 80;
        }
        return proxyPort;
    }

    public void setProxyProtocol(String proxyProtocol) {
        this.proxyProtocol = proxyProtocol;
    }

    public String getProxyProtocol() {
        if (proxyProtocol == null) {
          return "http";
        }
        return proxyProtocol;
    }

    public int getResponseCode() {
        return responseCode;
    }

    public HttpResponse getHttpResponse() {
        return response;
    }

    /** set the HttpConnection connectionTimeout in milliseconds. */
    public void setConnectTimeout(int milliseconds) {
        connectTimeout = milliseconds;
    }

    /** set the HttpConnection readTimeout in milliseconds. */
    public void setReadTimeout(int milliseconds) {
        readTimeout = milliseconds;
    }

    public Timeout getConnectTimeout() {
        return Timeout.ofMilliseconds(connectTimeout);
    }

    public Timeout getReadTimeout() {
        return Timeout.ofMilliseconds(readTimeout);
    }

    public static Throwable extractRootCause(Throwable t) {
        if (t.getCause() == null) {
            return t;
        }
        return extractRootCause(t.getCause());
    }

    /**
     * trys to grab any text after the error point that is already buffered to
     * help see xml errors. Wraps the XMLStreamException in a
     * {@link FDSNWSException} and rethrows it.
     * */
    void handleXmlStreamException(XMLStreamException e) throws FDSNWSException {
        String bufferedText = "";
        try {
            int avail = getInputStream().available();
            if (avail > 0) {
                byte[] b = new byte[avail];
                int numRead = getInputStream().read(b);
                bufferedText = new String(b, 0, numRead);
            }
        } catch(IOException ee) {}
        throw new FDSNWSException("Unable to load xml, text past error='" + bufferedText + "'", e, getConnectionUri());
    }

    public boolean isValidate() {
        return validate;
    }

    public void setValidate(boolean validate) {
        this.validate = validate;
    }

    public void close() {
        if (reader != null) {
            try {
                reader.close();
            } catch(XMLStreamException e) {
                logger.warn("can't close reader", e);
            }
            reader = null;
        }
        if (inputStream != null) {
            try {
                inputStream.close();
            } catch(MalformedChunkCodingException ee) {
            	//not sure, but don't think we care about this...
            } catch(IOException e) {
                logger.warn("can't close inputstream: "+connectionUri, e);
            } finally {
            	inputStream = null;
            }
            inputStream = null;
        }
        if (tempFile != null ) {
            tempFile.delete();
            tempFile = null;
        }
        if (response != null) {
            try {
                response.close();
            } catch(javax.net.ssl.SSLException e) {
                // oh well
            } catch(IOException e) {
                logger.warn("can't close response", e);
            } finally {
            	response = null;
            }
            response = null;
        }
    }

    static XMLValidationSchemaFactory sfactory;

    static HashMap<URL, XMLValidationSchema> schemaCache = new HashMap<URL, XMLValidationSchema>();
    
    public static final String DEFAULT_USER_AGENT = "SeisFile-"+BuildVersion.getVersion();
    
    String userAgent = DEFAULT_USER_AGENT;

    String acceptHeader = "application/xml";

    int responseCode;

    boolean error;

    String errorMessage;

    boolean empty;

    XMLEventReader reader;

    InputStream inputStream;

    File tempFile = null;

    ClassicHttpResponse response;

    protected String proxyHost = null;

    protected int proxyPort = -1;

    protected String proxyProtocol = null;

    protected String token;

    // URLConnection urlConn;
    protected URI connectionUri;

    public static String AUTHORIZATION_HEADER = "Authorization";

    protected int connectTimeout = DEFAULT_CONNECT_TIMEOUT;

    protected int readTimeout = DEFAULT_READ_TIMEOUT;

    protected boolean validate = false;

    public static int DEFAULT_CONNECT_TIMEOUT = 10 * 1000;

    public static int DEFAULT_READ_TIMEOUT = 60 * 1000;

    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(AbstractFDSNQuerier.class);
}
