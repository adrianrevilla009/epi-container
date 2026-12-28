FROM mitmproxy/mitmproxy:12.3.2
ENV PYTHONDONTWRITEBYTECODE=1
COPY epi_proxy.py /addon/
CMD ["mitmdump", "--listen-port", "8080", "-s", "/addon/epi_proxy.py", "--set", "flow_detail=0", "--set", "termlog_verbosity=warn"]
