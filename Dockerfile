# Project Ultron — Hardened non-root container image (Phase 10)
FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

RUN groupadd --gid 1001 ultron && \
    useradd --uid 1001 --gid ultron --create-home ultron

WORKDIR /app

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY --chown=ultron:ultron . .

RUN mkdir -p /app/memory /app/memory/backups /app/workspace && \
    chown -R ultron:ultron /app/memory /app/workspace

USER ultron

EXPOSE 8765

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
    CMD python3 main.py --healthcheck || exit 1

CMD ["python3", "main.py", "--serve", "--host", "0.0.0.0", "--port", "8765"]
