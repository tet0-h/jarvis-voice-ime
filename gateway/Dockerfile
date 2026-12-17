# Supply the approved Node Linux image by digest at build time.
ARG NODE_IMAGE
FROM ${NODE_IMAGE}
WORKDIR /app
# Archive extraction can leave 0600 files and 0700 directories.
COPY --chmod=0644 wav.mjs ./
COPY --chmod=0644 cloud/run.mjs cloud/firestore.mjs ./cloud/
RUN chmod 0755 /app /app/cloud
USER node
ENTRYPOINT ["node","cloud/run.mjs"]
