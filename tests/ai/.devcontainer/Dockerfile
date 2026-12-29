FROM node:24
# Empty, unless the computer that runs the tests has a proxy of its own.
COPY extra-ca.pem /extra-ca.pem
ENV NODE_EXTRA_CA_CERTS=/extra-ca.pem
RUN npm install -g @anthropic-ai/claude-code opencode-ai
