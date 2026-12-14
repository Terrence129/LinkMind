FROM python:3.12-slim
COPY requirements.txt /opt/
RUN pip install --no-cache-dir -r /opt/requirements.txt
COPY process.py /opt/process.py
USER 65534:65534
WORKDIR /tmp
ENTRYPOINT ["python","-IB","/opt/process.py"]
