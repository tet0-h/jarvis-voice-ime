ARG NODE_IMAGE
FROM ${NODE_IMAGE}
WORKDIR /app
COPY --chmod=0644 wav.mjs ./
COPY --chmod=0644 cloud/personal.mjs cloud/personal-policy.mjs cloud/speech.mjs cloud/vertex-transcribe.mjs cloud/vertex-edit.mjs cloud/firestore.mjs ./cloud/
RUN chmod 0755 /app /app/cloud
USER node
ENTRYPOINT ["node","cloud/personal.mjs"]
