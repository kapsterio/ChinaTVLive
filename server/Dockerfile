FROM python:3.12-slim

WORKDIR /app
COPY iptv_server.py sources.json /app/

ENV TZ=Asia/Shanghai
ENV PORT=8765
ENV DISCOVER_PORT=8768
ENV REFRESH_HOUR=4
ENV DATA_DIR=/app/data

EXPOSE 8765/tcp 8768/udp
VOLUME ["/app/data"]

CMD ["python3", "-u", "/app/iptv_server.py"]
