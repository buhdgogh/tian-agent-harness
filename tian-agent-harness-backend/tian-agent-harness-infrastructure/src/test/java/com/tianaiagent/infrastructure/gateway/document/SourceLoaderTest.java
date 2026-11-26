package com.tianaiagent.infrastructure.gateway.document;

import com.tianaiagent.types.config.DocMcpProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doReturn;
import static org.mockito.ArgumentMatchers.any;

class SourceLoaderTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void loadsNativeAbsolutePathWithoutTreatingWindowsDriveAsUriScheme() throws Exception {
        Path source = Files.writeString(temporaryDirectory.resolve("medical.pdf"), "medical-document");
        DocMcpProperties properties = new DocMcpProperties();
        properties.setLocalSourceRoot(temporaryDirectory.toString());
        SourceLoader loader = new SourceLoader(mock(HttpClient.class), properties);

        SourceLoader.LoadedSource loaded = loader.load(source.toAbsolutePath().toString());

        assertThat(loaded.bytes()).isEqualTo(Files.readAllBytes(source));
        assertThat(loaded.fileName()).isEqualTo("medical.pdf");
        assertThat(loaded.publicUri()).isEqualTo(source.toRealPath().toUri().toString());
    }

    @Test
    void closesResponseBodyOnHttpFailure() throws Exception {
        InputStream body = spy(new ByteArrayInputStream(new byte[0]));
        SourceLoader loader = remoteLoader(503, Map.of(), body, new DocMcpProperties());
        assertThatThrownBy(() -> loader.load("https://93.184.216.34/document.pdf"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("503");
        verify(body).close();
    }

    @Test
    void closesResponseBodyWhenDeclaredSizeExceedsLimit() throws Exception {
        InputStream body = spy(new ByteArrayInputStream(new byte[0]));
        DocMcpProperties properties = new DocMcpProperties();
        properties.setMaxSourceBytes(10);
        SourceLoader loader = remoteLoader(200, Map.of("Content-Length", List.of("11")), body, properties);
        assertThatThrownBy(() -> loader.load("https://93.184.216.34/document.pdf"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("大小限制");
        verify(body).close();
    }

    @Test
    void enforcesActualSizeWithoutContentLengthAndClosesBody() throws Exception {
        InputStream body = spy(new ByteArrayInputStream(new byte[11]));
        DocMcpProperties properties = new DocMcpProperties();
        properties.setMaxSourceBytes(10);
        SourceLoader loader = remoteLoader(200, Map.of(), body, properties);
        assertThatThrownBy(() -> loader.load("https://93.184.216.34/document.pdf"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("大小限制");
        verify(body).close();
    }

    @Test
    void usesFallbackNameForRemoteDirectoryUrl() throws Exception {
        InputStream body = spy(new ByteArrayInputStream("document".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        SourceLoader loader = remoteLoader(200, Map.of(), body, new DocMcpProperties());
        var loaded = loader.load("https://93.184.216.34/");
        assertThat(loaded.fileName()).isEqualTo("remote-document");
        assertThat(loaded.bytes()).asString().isEqualTo("document");
        verify(body).close();
    }

    @SuppressWarnings("unchecked")
    private SourceLoader remoteLoader(int status, Map<String, List<String>> headers,
                                      InputStream body, DocMcpProperties properties) throws Exception {
        HttpClient http = mock(HttpClient.class);
        HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.headers()).thenReturn(HttpHeaders.of(headers, (name, value) -> true));
        when(response.body()).thenReturn(body);
        doReturn(response).when(http).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        return new SourceLoader(http, properties);
    }

    @Test
    void rejectsRegularFilesOutsideConfiguredUploadDirectory() throws Exception {
        Path uploads = Files.createDirectory(temporaryDirectory.resolve("uploads"));
        Path privateFile = Files.writeString(temporaryDirectory.resolve("private.txt"), "private");
        DocMcpProperties properties = new DocMcpProperties();
        properties.setLocalSourceRoot(uploads.toString());
        var loader = new SourceLoader(mock(HttpClient.class), properties);

        assertThatThrownBy(() -> loader.load(privateFile.toString())).isInstanceOf(IllegalArgumentException.class);
    }
}
