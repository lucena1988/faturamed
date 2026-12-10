# Cache opcional do Maven para o CI: docker build --build-context m2cache=$HOME/.m2 .
# Sem o argumento e um estagio vazio e o build baixa tudo, como sempre.
FROM scratch AS m2cache

FROM maven:3.9-eclipse-temurin-26 AS build
WORKDIR /app
COPY --from=m2cache / /root/.m2/
# O Maven Central limita downloads em rajada (HTTP 429) dos runners compartilhados do CI.
# O resolver tenta de novo com espera crescente, e o passo inteiro e repetido se ainda falhar.
# trackingFilename: o cache vem do runner (outro Maven, outro settings.xml). Com o rastreio padrao (_remote.repositories)
# o Maven recusava arquivos que estavam no cache ("present, but unavailable") e ia ao Central, caindo no 429.
# Com outro nome de rastreio, o que ja esta no cache vale como local e so o que falta e baixado.
ENV MAVEN_ARGS="-B -Daether.enhancedLocalRepository.trackingFilename=_faturamed.repositories -Daether.connector.http.retryHandler.count=8 -Daether.connector.http.retryHandler.interval=10000 -Daether.connector.http.retryHandler.serviceUnavailable=429,503 -Daether.connector.basic.threads=2"
COPY pom.xml .
# Primeiro sem rede (cache completo nao toca o Central); se faltar algo, baixa com as novas tentativas.
RUN (mvn -o -q dependency:go-offline && echo "Dependencias resolvidas pelo cache") \
    || mvn dependency:go-offline \
    || (echo "Nova tentativa em 60s" && sleep 60 && mvn dependency:go-offline) \
    || (echo "Nova tentativa em 120s" && sleep 120 && mvn dependency:go-offline)
COPY src ./src
RUN mvn package -DskipTests \
    || (echo "Nova tentativa em 60s" && sleep 60 && mvn package -DskipTests)

FROM eclipse-temurin:25-jre
# OCR local: RapidOCR (PP-OCRv5 Latin em ONNX CPU + zxing-cpp) como motor principal
# e Tesseract como fallback automatico. Modelos pre-baixados no build (zero rede em producao).
RUN apt-get update && apt-get install -y --no-install-recommends \
      tesseract-ocr \
      tesseract-ocr-por \
      python3 \
      python3-venv \
      libgl1 \
      libglib2.0-0 \
    && rm -rf /var/lib/apt/lists/* \
    && python3 -m venv /opt/ocr-venv \
    && /opt/ocr-venv/bin/pip install --no-cache-dir \
      rapidocr \
      onnxruntime \
      opencv-python-headless \
      pillow \
      zxing-cpp
WORKDIR /app
COPY scripts/ocr_etiquetas.py /app/ocr_etiquetas.py
RUN /opt/ocr-venv/bin/python /app/ocr_etiquetas.py --warmup
COPY --from=build /app/target/faturamed-0.0.1-SNAPSHOT.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
