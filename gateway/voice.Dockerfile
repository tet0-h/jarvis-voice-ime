ARG NODE_IMAGE
FROM ${NODE_IMAGE}
WORKDIR /app
COPY --chmod=0644 wav.mjs interaction.mjs ./
COPY --chmod=0644 cloud/voice.mjs cloud/speech.mjs cloud/firestore.mjs ./cloud/
RUN chmod 0755 /app /app/cloud
USER node
ENTRYPOINT ["node","cloud/voice.mjs"]
